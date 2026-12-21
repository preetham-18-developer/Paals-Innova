"""SmartNav v2 — voice-intent-service (Python 3.11+ / FastAPI / HTTP/2 / Redis)."""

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

try:
    import redis.asyncio as aioredis
except ImportError:  # pragma: no cover
    aioredis = None  # type: ignore

from app.intent_core import (
    ALLOWED_AUDIO_MIMES,
    GEMINI_BASE_URL,
    GEMINI_FALLBACK_MODEL,
    GEMINI_PRIMARY_MODEL,
    MAX_AUDIO_BYTES,
    MAX_TRANSCRIPT_LEN,
    NVIDIA_ENDPOINT,
    NVIDIA_FALLBACK_MODEL,
    SYSTEM_INSTRUCTION,
    build_text_cache_key,
    extract_json_object,
    is_cacheable_intent,
    normalize_language,
    sanitize_history,
    sanitize_text,
    validate_intent_payload,
)

INTENT_CACHE_TTL_SECONDS = int(os.getenv("INTENT_CACHE_TTL_SECONDS", "3600"))
TEXT_PRIMARY_TIMEOUT_S = float(os.getenv("TEXT_PRIMARY_TIMEOUT_S", "3.0"))
AUDIO_PRIMARY_TIMEOUT_S = float(os.getenv("AUDIO_PRIMARY_TIMEOUT_S", "5.0"))
FALLBACK_TIMEOUT_S = float(os.getenv("FALLBACK_TIMEOUT_S", "2.5"))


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
                "service": "voice-intent-service",
                "retryable": retryable,
            },
            "traceId": trace_id,
        },
    )


def _create_http_client() -> httpx.AsyncClient:
    limits = httpx.Limits(max_connections=40, max_keepalive_connections=20, keepalive_expiry=60.0)
    timeout = httpx.Timeout(connect=1.5, read=5.5, write=2.0, pool=1.0)
    return httpx.AsyncClient(http2=True, limits=limits, timeout=timeout)


@asynccontextmanager
async def lifespan(app: FastAPI):
    app.state.http_client = _create_http_client()
    redis_url = os.getenv("REDIS_URL", "").strip()
    redis_client = None
    if redis_url and aioredis is not None:
        redis_client = aioredis.from_url(redis_url, decode_responses=True, socket_timeout=0.3, socket_connect_timeout=0.3)
    app.state.redis = redis_client
    try:
        yield
    finally:
        await app.state.http_client.aclose()
        if app.state.redis is not None:
            await app.state.redis.aclose()


app = FastAPI(title="SmartNav Voice Intent Service", version="2.0.0", lifespan=lifespan)


def _verify_internal_token(provided: str | None) -> None:
    expected = os.getenv("INTERNAL_SERVICE_TOKEN", "").strip()
    if expected and provided != expected:
        raise HTTPException(status_code=401, detail="Invalid internal service token.")


async def _call_gemini(
    client: httpx.AsyncClient,
    api_key: str,
    model: str,
    contents: list[dict[str, Any]],
    timeout_s: float,
) -> dict[str, Any]:
    url = f"{GEMINI_BASE_URL}/{model}:generateContent"
    payload = {
        "systemInstruction": {"parts": [{"text": SYSTEM_INSTRUCTION}]},
        "contents": contents,
        "generationConfig": {
            "temperature": 0.1,
            "maxOutputTokens": 600,
            "responseMimeType": "application/json",
            "thinkingConfig": {"thinkingLevel": "MINIMAL"},
        },
    }
    resp = await client.post(url, headers={"x-goog-api-key": api_key}, json=payload, timeout=timeout_s)
    if resp.status_code == 400 and "INVALID_ARGUMENT" in resp.text:
        raise ValueError("AUDIO_UNINTELLIGIBLE")
    resp.raise_for_status()
    data = resp.json()
    parts = (((data.get("candidates") or [{}])[0]).get("content") or {}).get("parts") or []
    raw_text = "".join(p.get("text", "") for p in parts if isinstance(p, dict)).strip()
    parsed = extract_json_object(raw_text)
    if parsed is None:
        raise RuntimeError(f"Gemini model {model} returned malformed JSON")
    return parsed


async def _call_nvidia_text_fallback(
    client: httpx.AsyncClient,
    nvidia_key: str,
    context_header: str,
    transcript: str,
    timeout_s: float,
) -> dict[str, Any]:
    payload = {
        "model": NVIDIA_FALLBACK_MODEL,
        "messages": [
            {"role": "system", "content": SYSTEM_INSTRUCTION},
            {"role": "user", "content": f'{context_header}\nSpoken transcript: "{transcript}"'},
        ],
        "chat_template_kwargs": {"enable_thinking": False},
        "max_tokens": 450,
        "temperature": 0.1,
    }
    resp = await client.post(
        NVIDIA_ENDPOINT,
        headers={"Authorization": f"Bearer {nvidia_key}", "Content-Type": "application/json"},
        json=payload,
        timeout=timeout_s,
    )
    resp.raise_for_status()
    data = resp.json()
    raw_text = (((data.get("choices") or [{}])[0]).get("message") or {}).get("content") or ""
    parsed = extract_json_object(raw_text)
    if parsed is None:
        raise RuntimeError("NVIDIA fallback returned malformed JSON")
    return parsed


async def _parse_request(request: Request) -> tuple[str, bytes | None, str, str, bool, str, list[dict[str, str]]]:
    ctype = (request.headers.get("content-type") or "").lower()
    if "multipart/form-data" in ctype:
        form = await request.form()
        transcript = str(form.get("transcript") or "").strip()
        lang = normalize_language(str(form.get("language") or "en"))
        auto_detect = str(form.get("autoDetectLanguage") or "true").lower() != "false"
        user_name = sanitize_text(form.get("userName") or "", 60)
        raw_hist = form.get("conversationHistory")
        history = sanitize_history(json.loads(raw_hist)) if isinstance(raw_hist, str) and raw_hist.strip() else []
        upload = form.get("audio")
        audio_bytes = None
        audio_mime = ""
        if upload is not None and hasattr(upload, "read"):
            audio_bytes = await upload.read()
            audio_mime = (getattr(upload, "content_type", "") or "").split(";")[0].lower().strip()
        return transcript, audio_bytes, audio_mime, lang, auto_detect, user_name, history

    try:
        body = await request.json()
    except Exception:
        raise HTTPException(status_code=400, detail="Invalid JSON body.")
    if not isinstance(body, dict):
        raise HTTPException(status_code=400, detail="JSON body must be an object.")

    transcript = str(body.get("transcript") or "").strip()
    lang = normalize_language(body.get("language"))
    auto_detect = bool(body.get("autoDetectLanguage", True))
    user_name = sanitize_text(body.get("userName") or "", 60)
    history = sanitize_history(body.get("conversationHistory"))

    audio_raw = body.get("audio")
    audio_bytes = None
    audio_mime = str(body.get("audioMimeType") or "").split(";")[0].lower().strip()
    if isinstance(audio_raw, str) and audio_raw.strip():
        data_str = audio_raw.strip()
        if data_str.startswith("data:"):
            try:
                header, b64_part = data_str.split(",", 1)
                audio_mime = header[5:].split(";")[0].lower().strip()
                data_str = b64_part
            except ValueError:
                raise HTTPException(status_code=400, detail="Invalid audio data URL.")
        try:
            audio_bytes = base64.b64decode(data_str, validate=True)
        except Exception:
            raise HTTPException(status_code=400, detail="Invalid base64 audio encoding.")
    return transcript, audio_bytes, audio_mime, lang, auto_detect, user_name, history


@app.get("/health")
async def health() -> dict[str, Any]:
    gemini_ok = bool(_resolve_gemini_key())
    nvidia_ok = bool(_resolve_nvidia_key())
    redis_ok = False
    if app.state.redis is not None:
        try:
            redis_ok = bool(await app.state.redis.ping())
        except Exception:
            redis_ok = False
    return {
        "status": "UP" if (gemini_ok or nvidia_ok) else "DEGRADED",
        "service": "voice-intent-service",
        "primaryModel": GEMINI_PRIMARY_MODEL,
        "fallbackModel": NVIDIA_FALLBACK_MODEL,
        "geminiConfigured": gemini_ok,
        "nvidiaConfigured": nvidia_ok,
        "keyConfigured": gemini_ok or nvidia_ok,
        "redisConnected": redis_ok,
    }


@app.post("/api/voice-intent")
@app.post("/v2/intent")
@app.post("/v2/intent/text")
async def classify_voice_intent(
    request: Request,
    x_internal_service_token: str | None = Header(default=None),
    x_request_id: str | None = Header(default=None),
) -> JSONResponse:
    _verify_internal_token(x_internal_service_token)
    trace_id = x_request_id or ""
    started = time.perf_counter()

    try:
        transcript, audio_bytes, audio_mime, lang, auto_detect, user_name, history = await _parse_request(request)
    except HTTPException as exc:
        return _error_response(exc.status_code, "VALIDATION_ERROR", str(exc.detail), False, trace_id)

    has_audio = audio_bytes is not None
    if has_audio:
        assert audio_bytes is not None
        if audio_mime not in ALLOWED_AUDIO_MIMES:
            return _error_response(400, "VALIDATION_ERROR", f"Unsupported audio format: {audio_mime or 'unknown'}.", False, trace_id)
        if len(audio_bytes) < 24:
            return _error_response(400, "VALIDATION_ERROR", "Audio payload is empty.", False, trace_id)
        if len(audio_bytes) > MAX_AUDIO_BYTES:
            return _error_response(413, "PAYLOAD_TOO_LARGE", "Audio exceeds 3 MB limit.", False, trace_id)
    elif not transcript:
        return _error_response(400, "VALIDATION_ERROR", "Provide either transcript or audio.", False, trace_id)

    if len(transcript) > MAX_TRANSCRIPT_LEN:
        return _error_response(400, "VALIDATION_ERROR", "Transcript exceeds 500 characters.", False, trace_id)

    gemini_key = _resolve_gemini_key()
    nvidia_key = _resolve_nvidia_key()
    if not gemini_key and not (nvidia_key and transcript and not has_audio):
        return _error_response(503, "SERVICE_UNAVAILABLE", "No compatible AI provider key configured.", False, trace_id)

    # Redis cache lookup strictly for TEXT intents (never audio or SOS)
    cache_key = None
    if not has_audio and transcript:
        cache_key = build_text_cache_key(lang, transcript, history)
        if app.state.redis is not None:
            try:
                cached = await app.state.redis.get(cache_key)
                if cached:
                    cached_obj = json.loads(cached)
                    if cached_obj.get("intent") != "sos_confirmation":
                        latency_ms = round((time.perf_counter() - started) * 1000)
                        return JSONResponse(content={
                            "success": True,
                            "data": {**cached_obj, "cacheHit": True, "latencyMs": latency_ms},
                        })
            except Exception:
                pass

    hist_block = ""
    if history:
        hist_block = "\nRecent context:\n" + "\n".join(f"{h['role']}: {h['text']}" for h in history)
    context_header = (
        f'Preferred language: "{lang}" | Auto-detect: {auto_detect}'
        + (f' | User name: "{user_name}"' if user_name else "")
        + hist_block
    )

    if has_audio:
        assert audio_bytes is not None
        contents = [{
            "role": "user",
            "parts": [
                {"inlineData": {"mimeType": audio_mime, "data": base64.b64encode(audio_bytes).decode("ascii")}},
                {"text": f"{context_header}\nTranscribe audio, detect language, and classify intent."},
            ],
        }]
    else:
        contents = [{"role": "user", "parts": [{"text": f'{context_header}\nSpoken transcript: "{transcript}"'}]}]

    client: httpx.AsyncClient = app.state.http_client
    last_status = 502
    last_msg = "Voice intent classification failed."

    if gemini_key:
        for idx, model in enumerate((GEMINI_PRIMARY_MODEL, GEMINI_FALLBACK_MODEL)):
            timeout_s = (AUDIO_PRIMARY_TIMEOUT_S if has_audio else TEXT_PRIMARY_TIMEOUT_S) if idx == 0 else FALLBACK_TIMEOUT_S
            try:
                raw_obj = await _call_gemini(client, gemini_key, model, contents, timeout_s)
                intent_obj = validate_intent_payload(raw_obj, lang, transcript, is_audio_input=has_audio)
                result_payload = {**intent_obj, "provider": "gemini", "model": model}
                if cache_key and app.state.redis is not None and is_cacheable_intent(intent_obj):
                    try:
                        await app.state.redis.set(cache_key, json.dumps(result_payload), ex=INTENT_CACHE_TTL_SECONDS)
                    except Exception:
                        pass
                latency_ms = round((time.perf_counter() - started) * 1000)
                return JSONResponse(content={
                    "success": True,
                    "data": {**result_payload, "cacheHit": False, "latencyMs": latency_ms},
                })
            except ValueError:
                return _error_response(422, "AUDIO_UNINTELLIGIBLE", "Recorded audio was unclear or corrupted.", False, trace_id)
            except httpx.TimeoutException:
                last_status, last_msg = 504, "Gemini intent request timed out."
            except Exception as exc:
                last_status, last_msg = 502, f"Gemini error: {exc}"

    if nvidia_key and transcript and not has_audio:
        try:
            raw_obj = await _call_nvidia_text_fallback(client, nvidia_key, context_header, transcript, FALLBACK_TIMEOUT_S)
            intent_obj = validate_intent_payload(raw_obj, lang, transcript, is_audio_input=False)
            result_payload = {**intent_obj, "provider": "nvidia", "model": NVIDIA_FALLBACK_MODEL}
            if cache_key and app.state.redis is not None and is_cacheable_intent(intent_obj):
                try:
                    await app.state.redis.set(cache_key, json.dumps(result_payload), ex=INTENT_CACHE_TTL_SECONDS)
                except Exception:
                    pass
            latency_ms = round((time.perf_counter() - started) * 1000)
            return JSONResponse(content={
                "success": True,
                "data": {**result_payload, "cacheHit": False, "latencyMs": latency_ms},
            })
        except httpx.TimeoutException:
            last_status, last_msg = 504, "NVIDIA intent fallback timed out."
        except Exception as exc:
            last_status, last_msg = 502, f"NVIDIA fallback error: {exc}"

    return _error_response(last_status, "UPSTREAM_TIMEOUT" if last_status == 504 else "UPSTREAM_AI_ERROR", last_msg, True, trace_id)
