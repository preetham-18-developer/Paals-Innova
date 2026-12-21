"""SmartNav v2 — cv-hazard-service (Python 3.11+ / FastAPI / OpenCV / ONNX Runtime / WebSocket)."""

from __future__ import annotations

import json
import os
from contextlib import asynccontextmanager
from typing import Any

from fastapi import FastAPI, File, Form, Header, HTTPException, Query, UploadFile, WebSocket, WebSocketDisconnect
from fastapi.responses import JSONResponse

try:
    import redis.asyncio as aioredis
except ImportError:  # pragma: no cover
    aioredis = None  # type: ignore

from app.cv_core import MAX_FRAME_BYTES, StaircaseOnnxRunner, analyze_camera_quality_frame

WS_TICKET_PREFIX = "smartnav:v2:ws:ticket:"


def _error_response(status: int, code: str, message: str, retryable: bool, trace_id: str = "") -> JSONResponse:
    return JSONResponse(
        status_code=status,
        content={
            "success": False,
            "error": {
                "code": code,
                "message": message,
                "service": "cv-hazard-service",
                "retryable": retryable,
            },
            "traceId": trace_id,
        },
    )


@asynccontextmanager
async def lifespan(app: FastAPI):
    model_path = os.getenv("STAIRCASE_ONNX_MODEL_PATH", "/models/staircase.onnx")
    app.state.staircase_runner = StaircaseOnnxRunner(model_path=model_path)

    redis_url = os.getenv("REDIS_URL", "").strip()
    redis_client = None
    if redis_url and aioredis is not None:
        redis_client = aioredis.from_url(redis_url, decode_responses=True, socket_timeout=0.3, socket_connect_timeout=0.3)
    app.state.redis = redis_client
    try:
        yield
    finally:
        if app.state.redis is not None:
            await app.state.redis.aclose()


app = FastAPI(title="SmartNav CV Hazard Service", version="2.0.0", lifespan=lifespan)


def _verify_internal_token(provided: str | None) -> None:
    expected = os.getenv("INTERNAL_SERVICE_TOKEN", "").strip()
    if expected and provided != expected:
        raise HTTPException(status_code=401, detail="Invalid internal service token.")


async def _consume_ws_ticket(ticket: str | None) -> dict[str, Any] | None:
    """Atomically validates and deletes a 30s single-use ticket from Redis via GETDEL."""
    if not ticket:
        return None
    redis_client = app.state.redis
    if redis_client is None:
        return None
    raw = await redis_client.getdel(f"{WS_TICKET_PREFIX}{ticket.strip()}")
    if not raw:
        return None
    try:
        data = json.loads(raw)
        return data if isinstance(data, dict) else {"raw": raw}
    except Exception:
        return {"raw": raw}


@app.get("/health")
async def health() -> dict[str, Any]:
    runner: StaircaseOnnxRunner = app.state.staircase_runner
    redis_ok = False
    if app.state.redis is not None:
        try:
            redis_ok = bool(await app.state.redis.ping())
        except Exception:
            redis_ok = False
    return {
        "status": "UP",
        "service": "cv-hazard-service",
        "cameraQualityReady": True,
        "staircaseModelLoaded": runner.is_ready,
        "staircaseModelPath": runner.model_path or None,
        "staircaseModelNote": None if runner.is_ready else runner.load_error,
        "redisConnected": redis_ok,
    }


@app.post("/v2/camera-quality")
async def camera_quality_rest(
    frame: UploadFile = File(...),
    x_internal_service_token: str | None = Header(default=None),
    x_request_id: str | None = Header(default=None),
) -> JSONResponse:
    try:
        _verify_internal_token(x_internal_service_token)
    except HTTPException as exc:
        return _error_response(exc.status_code, "UNAUTHORIZED", str(exc.detail), False, x_request_id or "")

    raw_bytes = await frame.read()
    try:
        result = analyze_camera_quality_frame(raw_bytes)
        return JSONResponse(content={"success": True, "data": result})
    except OverflowError as exc:
        return _error_response(413, "PAYLOAD_TOO_LARGE", str(exc), False, x_request_id or "")
    except ValueError as exc:
        return _error_response(400, "VALIDATION_ERROR", str(exc), False, x_request_id or "")


@app.post("/api/staircase/analyze")
@app.post("/v2/staircase/classify")
async def analyze_staircase(
    frame: UploadFile = File(...),
    language: str = Form(default="en"),
    x_internal_service_token: str | None = Header(default=None),
    x_request_id: str | None = Header(default=None),
) -> JSONResponse:
    try:
        _verify_internal_token(x_internal_service_token)
    except HTTPException as exc:
        return _error_response(exc.status_code, "UNAUTHORIZED", str(exc.detail), False, x_request_id or "")

    raw_bytes = await frame.read()
    runner: StaircaseOnnxRunner = app.state.staircase_runner
    try:
        result = runner.classify(raw_bytes, language=language)
        return JSONResponse(content={"success": result["status"] != "unavailable", "data": result})
    except OverflowError as exc:
        return _error_response(413, "PAYLOAD_TOO_LARGE", str(exc), False, x_request_id or "")
    except ValueError as exc:
        return _error_response(400, "VALIDATION_ERROR", str(exc), False, x_request_id or "")


@app.websocket("/ws/cv-check")
@app.websocket("/ws/v2/cv/camera-quality")
async def ws_cv_check(websocket: WebSocket, ticket: str | None = Query(default=None)) -> None:
    """
    Stateless binary JPEG WebSocket endpoint.
    Validates single-use 30s Redis ticket via GETDEL before accepting frames.
    All state (seq, last_state) is scoped strictly to this coroutine.
    """
    ticket_info = await _consume_ws_ticket(ticket)
    if ticket_info is None:
        await websocket.close(code=4401, reason="Invalid or expired WebSocket ticket")
        return

    await websocket.accept()
    seq = 0
    last_state: str | None = None

    try:
        while True:
            frame_bytes = await websocket.receive_bytes()
            if len(frame_bytes) > MAX_FRAME_BYTES:
                await websocket.send_json({"code": "PAYLOAD_TOO_LARGE", "message": "Frame exceeds 512 KB limit."})
                continue
            try:
                result = analyze_camera_quality_frame(frame_bytes)
                seq += 1
                state_changed = result["state"] != last_state
                last_state = result["state"]
                await websocket.send_json({
                    "seq": seq,
                    "type": "camera_quality_result",
                    "stateChanged": state_changed,
                    "payload": result,
                })
            except ValueError as exc:
                await websocket.send_json({"code": "VALIDATION_ERROR", "message": str(exc)})
    except WebSocketDisconnect:
        return
