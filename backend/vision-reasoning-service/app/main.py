"""SmartNav v2 — vision-reasoning-service (Python 3.11+ / FastAPI / Pillow / HTTP/2)."""

from __future__ import annotations

import base64
import json
import os
import time
from contextlib import asynccontextmanager
from typing import Any

import httpx
from fastapi import FastAPI, Header, HTTPException, Request
from fastapi.responses import JSONResponse

from app.image_ops import (
    JPEG_QUALITY,
    MAX_IMAGE_DIM,
    build_prompt,
    compress_image_to_jpeg,
    decode_data_url_image,
    normalize_language,
)

GEMINI_PRIMARY_MODEL = "gemini-3.5-flash-lite"
GEMINI_FALLBACK_MODEL = "gemini-3.5-flash"
NVIDIA_PRIMARY_MODEL = "nvidia/nemotron-3.5-super-vl-120b-a12b"

GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
NVIDIA_ENDPOINT = "https://integrate.api.nvidia.com/v1/chat/completions"

PRIMARY_TIMEOUT_S = float(os.getenv("VISION_PRIMARY_TIMEOUT_S", "4.5"))
FALLBACK_TIMEOUT_S = float(os.getenv("VISION_FALLBACK_TIMEOUT_S", "3.0"))


def _resolve_gemini_key() -> str:
    for name in ("GEMINI_API_KEY", "GOOGLE_GEMINI_API_KEY", "GOOGLE_API_KEY"):
        val = os.getenv(name, "").strip()
        if val:
            return val
    return ""


def _resolve_nvidia_key() -> str:
    return os.getenv("NVIDIA_API_KEY", "").strip()


def _error_response(status: int, code: str, message: str, retryable: bool, trace_id: str = "") -> JSONResponse:
    return JSONResponse(
        status_code=status,
        content={
            "success": False,
            "error": {
                "code": code,
                "message": message,
                "service": "vision-reasoning-service",
                "retryable": retryable,
            },
            "traceId": trace_id,
        },
    )


@asynccontextmanager
async def lifespan(app: FastAPI):
    limits = httpx.Limits(max_connections=30, max_keepalive_connections=15, keepalive_expiry=60.0)
    timeout = httpx.Timeout(connect=1.5, read=6.5, write=3.0, pool=1.0)
    app.state.http_client = httpx.AsyncClient(http2=True, limits=limits, timeout=timeout)
    try:
        yield
    finally:
        await app.state.http_client.aclose()


app = FastAPI(title="SmartNav Vision Reasoning Service", version="2.0.0", lifespan=lifespan)


def _verify_internal_token(provided: str | None) -> None:
    expected = os.getenv("INTERNAL_SERVICE_TOKEN", "").strip()
    if expected and provided != expected:
        raise HTTPException(status_code=401, detail="Invalid internal service token.")


async def _call_gemini_vision(
    client: httpx.AsyncClient,
    api_key: str,
    model: str,
    jpeg_bytes: bytes,
    prompt: str,
    timeout_s: float,
) -> str:
    url = f"{GEMINI_BASE_URL}/{model}:generateContent"
    payload = {
        "contents": [{
            "role": "user",
            "parts": [
                {"inlineData": {"mimeType": "image/jpeg", "data": base64.b64encode(jpeg_bytes).decode("ascii")}},
                {"text": prompt},
            ],
        }],
        "generationConfig": {
            "temperature": 0.15,
            "maxOutputTokens": 500,
            "thinkingConfig": {"thinkingLevel": "MINIMAL"},
        },
    }
    resp = await client.post(url, headers={"x-goog-api-key": api_key}, json=payload, timeout=timeout_s)
    resp.raise_for_status()
    data = resp.json()
    parts = (((data.get("candidates") or [{}])[0]).get("content") or {}).get("parts") or []
    text = "".join(p.get("text", "") for p in parts if isinstance(p, dict)).strip()
    if not text:
        raise RuntimeError(f"Gemini vision model {model} returned an empty response.")
    return text


async def _call_nvidia_vision(
    client: httpx.AsyncClient,
    nvidia_key: str,
    model: str,
    jpeg_bytes: bytes,
    prompt: str,
    timeout_s: float,
) -> str:
    b64 = base64.b64encode(jpeg_bytes).decode("ascii")
    payload = {
        "model": model,
        "messages": [{
            "role": "user",
            "content": [
                {"type": "text", "text": prompt},
                {"type": "image_url", "image_url": {"url": f"data:image/jpeg;base64,{b64}"}},
            ],
        }],
        "chat_template_kwargs": {"enable_thinking": False},
        "max_tokens": 500,
        "temperature": 0.15,
    }
    resp = await client.post(
        NVIDIA_ENDPOINT,
        headers={"Authorization": f"Bearer {nvidia_key}", "Content-Type": "application/json"},
        json=payload,
        timeout=timeout_s,
    )
    resp.raise_for_status()
    data = resp.json()
    message = ((data.get("choices") or [{}])[0]).get("message") or {}
    text = (message.get("content") or "").strip()
    if not text:
        raise RuntimeError(f"NVIDIA vision model {model} returned an empty response.")
    return text


async def _parse_request(request: Request) -> tuple[bytes, str, str, str, str, Any]:
    ctype = (request.headers.get("content-type") or "").lower()
    if "multipart/form-data" in ctype:
        form = await request.form()
        upload = form.get("image")
        if upload is None or not hasattr(upload, "read"):
            raise HTTPException(status_code=400, detail="Missing image file field.")
        raw_bytes = await upload.read()
        mode = str(form.get("mode") or "scene")
        custom_prompt = str(form.get("customPrompt") or "")
        lang = normalize_language(str(form.get("language") or "en"))
        prefer = str(form.get("preferProvider") or "gemini").lower().strip()
        raw_hist = form.get("conversationHistory")
        history = json.loads(raw_hist) if isinstance(raw_hist, str) and raw_hist.strip() else []
        return raw_bytes, mode, custom_prompt, lang, prefer, history

    try:
        body = await request.json()
    except Exception:
        raise HTTPException(status_code=400, detail="Invalid JSON body.")
    if not isinstance(body, dict):
        raise HTTPException(status_code=400, detail="JSON body must be an object.")
    image_field = body.get("image")
    if not isinstance(image_field, str) or not image_field.strip():
        raise HTTPException(status_code=400, detail='Missing required "image" Data URL field.')
    raw_bytes = decode_data_url_image(image_field)
    return (
        raw_bytes,
        str(body.get("mode") or "scene"),
        str(body.get("customPrompt") or ""),
        normalize_language(body.get("language")),
        str(body.get("preferProvider") or "gemini").lower().strip(),
        body.get("conversationHistory") or [],
    )


@app.get("/health")
async def health() -> dict[str, Any]:
    gemini_ok = bool(_resolve_gemini_key())
    nvidia_ok = bool(_resolve_nvidia_key())
    return {
        "status": "UP" if (gemini_ok or nvidia_ok) else "DEGRADED",
        "service": "vision-reasoning-service",
        "primaryModel": GEMINI_PRIMARY_MODEL,
        "fallbackModel": NVIDIA_PRIMARY_MODEL,
        "geminiConfigured": gemini_ok,
        "nvidiaConfigured": nvidia_ok,
        "keyConfigured": bool(gemini_ok or nvidia_ok),
    }


@app.post("/api/vision")
@app.post("/v2/analyze")
async def analyze_vision(
    request: Request,
    x_internal_service_token: str | None = Header(default=None),
    x_request_id: str | None = Header(default=None),
) -> JSONResponse:
    _verify_internal_token(x_internal_service_token)
    trace_id = x_request_id or ""
    started = time.perf_counter()

    gemini_key = _resolve_gemini_key()
    nvidia_key = _resolve_nvidia_key()
    if not gemini_key and not nvidia_key:
        return _error_response(503, "SERVICE_UNAVAILABLE", "No vision provider API key configured.", False, trace_id)

    try:
        raw_bytes, mode, custom_prompt, lang, prefer, history = await _parse_request(request)
        jpeg_bytes, width, height = compress_image_to_jpeg(raw_bytes, MAX_IMAGE_DIM, JPEG_QUALITY)
    except HTTPException as exc:
        return _error_response(exc.status_code, "VALIDATION_ERROR", str(exc.detail), False, trace_id)
    except OverflowError as exc:
        return _error_response(413, "PAYLOAD_TOO_LARGE", str(exc), False, trace_id)
    except ValueError as exc:
        return _error_response(400, "VALIDATION_ERROR", str(exc), False, trace_id)

    prompt = build_prompt(mode, custom_prompt, lang, history)
    client: httpx.AsyncClient = app.state.http_client

    # Build bounded candidate plan: 1 primary + max 1 fallback
    candidates: list[tuple[str, str, float]] = []
    if gemini_key and (prefer != "nvidia" or not nvidia_key):
        candidates.append(("gemini", GEMINI_PRIMARY_MODEL, PRIMARY_TIMEOUT_S))
        if nvidia_key:
            candidates.append(("nvidia", NVIDIA_PRIMARY_MODEL, FALLBACK_TIMEOUT_S))
        else:
            candidates.append(("gemini", GEMINI_FALLBACK_MODEL, FALLBACK_TIMEOUT_S))
    elif nvidia_key:
        candidates.append(("nvidia", NVIDIA_PRIMARY_MODEL, PRIMARY_TIMEOUT_S))
        if gemini_key:
            candidates.append(("gemini", GEMINI_PRIMARY_MODEL, FALLBACK_TIMEOUT_S))

    last_status = 502
    last_msg = "Vision AI service is unavailable."

    for provider, model, timeout_s in candidates:
        try:
            if provider == "gemini":
                description = await _call_gemini_vision(client, gemini_key, model, jpeg_bytes, prompt, timeout_s)
            else:
                description = await _call_nvidia_vision(client, nvidia_key, model, jpeg_bytes, prompt, timeout_s)
            latency_ms = round((time.perf_counter() - started) * 1000)
            return JSONResponse(content={
                "success": True,
                "data": {
                    "description": description,
                    "mode": mode,
                    "language": lang,
                    "provider": provider,
                    "model": model,
                    "imageResizedTo": {"width": width, "height": height},
                    "latencyMs": latency_ms,
                },
            })
        except httpx.TimeoutException:
            last_status, last_msg = 504, f"{provider} vision request timed out."
        except Exception as exc:
            last_status, last_msg = 502, f"{provider} vision error: {exc}"

    # Strictly NO fake/demo fallback responses
    return _error_response(
        last_status,
        "UPSTREAM_TIMEOUT" if last_status == 504 else "UPSTREAM_AI_ERROR",
        last_msg,
        True,
        trace_id,
    )
