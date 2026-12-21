# SmartNav v2 (Argus AI) — Service Contract Matrix

> **Phase 1 Blueprint** · Base path: `e:\Argus\SmartNav-v2\docs\architecture\service-contract-matrix.md`
>
> All external client traffic from `frontend/` enters exclusively through `core-platform-service` (Java 21 / Spring Boot 3 WebFlux).
> Internal Python FastAPI services (`voice-intent-service`, `vision-reasoning-service`, `cv-hazard-service`) bind to the internal Docker network only and are never exposed publicly.

## 1. Service Topology & Port Map

| Service | Runtime | Internal Port | Public Prefix (via Gateway) | Auth Policy |
| :--- | :--- | :---: | :--- | :--- |
| `core-platform-service` | Java 21 / Spring Boot 3 / WebFlux | `8080` | `/` (Gateway root) | Device/User JWT (`X-Device-Id` / `Authorization: Bearer`) on profile & SOS mutations; anonymous read-only public config & health |
| `voice-intent-service` | Python 3.11+ / FastAPI / httpx HTTP/2 | `8001` | `/api/v2/voice/*` | Internal network + `X-Internal-Service-Token` |
| `vision-reasoning-service` | Python 3.11+ / FastAPI / Pillow / httpx HTTP/2 | `8002` | `/api/v2/vision/*` | Internal network + `X-Internal-Service-Token` |
| `cv-hazard-service` | Python 3.11+ / FastAPI / OpenCV / ONNX Runtime | `8003` | `/api/v2/cv/*` + `ws://.../ws/v2/cv/*` | Internal network + short-lived WS ticket issued by Gateway |
| `postgres` | PostgreSQL 16 | `5432` | None (internal) | SCRAM-SHA-256 |
| `redis` | Redis 7 | `6379` | None (internal) | `REDIS_PASSWORD` |

## 2. Standard Error Envelope (All Services)

Every non-2xx HTTP response across Java and Python services MUST return:

```json
{
  "success": false,
  "error": {
    "code": "RATE_LIMITED",
    "message": "Too many requests. Retry in 12 seconds.",
    "service": "core-platform-service",
    "retryable": true,
    "retryAfterSeconds": 12
  },
  "traceId": "01J8X9Z4M2K8P5Q7R3T6V1W0N2",
  "timestamp": "2026-12-19T09:40:00Z"
}
```

### Standard HTTP Status / Error Codes

| HTTP | Error `code` | Meaning | `retryable` |
| :---: | :--- | :--- | :---: |
| `400` | `VALIDATION_ERROR` | Malformed JSON, missing field, invalid E.164 phone, unsupported MIME | `false` |
| `401` | `UNAUTHORIZED` | Missing/invalid JWT or internal service token | `false` |
| `403` | `ORIGIN_NOT_ALLOWED` | CORS origin failed allowlist check | `false` |
| `404` | `NOT_FOUND` | Profile/contact/SOS event not found | `false` |
| `409` | `DUPLICATE_EVENT` | Idempotency conflict on `event_id` with differing payload | `false` |
| `413` | `PAYLOAD_TOO_LARGE` | Image > 4 MB or audio > 3 MB | `false` |
| `422` | `AUDIO_UNINTELLIGIBLE` | Silent, clipped, or corrupted voice payload | `false` |
| `429` | `RATE_LIMITED` / `SOS_COOLDOWN_ACTIVE` | Redis sliding-window limit or 60s SOS cooldown hit | `true` |
| `502` | `UPSTREAM_AI_ERROR` | Gemini / NVIDIA / Twilio / n8n returned non-2xx or invalid schema | `true` |
| `503` | `SERVICE_UNAVAILABLE` / `CIRCUIT_OPEN` | Resilience4j breaker open or required API key missing | `true` |
| `504` | `UPSTREAM_TIMEOUT` | Request exceeded configured deadline budget | `true` |

## 3. Common Headers

| Header | Direction | Purpose |
| :--- | :--- | :--- |
| `X-Request-Id` / `traceparent` | Client → Gateway → Services | Distributed W3C trace propagation |
| `X-Device-Id` | Client → Gateway | Anonymous/device scoping before full login |
| `X-Internal-Service-Token` | Gateway → Python | Shared secret preventing direct internal access |
| `Idempotency-Key` | Client → Gateway | Mirrors `event_id` for `POST /api/v2/sos/trigger` |
| `Retry-After` | Gateway → Client | Seconds to wait on `429` / `503` |

---

## 4. `core-platform-service` (Java 21 / Spring Boot 3 / WebFlux — Port `8080`)

### 4.1 Health & Public Runtime Config

| Method | Path | Timeout Budget | Rate Limit |
| :--- | :--- | :---: | :--- |
| `GET` | `/actuator/health/liveness` | `50 ms` | Unlimited |
| `GET` | `/actuator/health/readiness` | `150 ms` | Unlimited |
| `GET` | `/api/v2/health/aggregate` | `200 ms` | 60 req/min/IP |
| `GET` | `/api/v2/config` | `100 ms` | 60 req/min/IP (`Cache-Control: public, max-age=300`) |

**`GET /api/v2/config` — Response `200`:**
```json
{
  "success": true,
  "data": {
    "supportedLanguages": ["en", "te", "hi"],
    "modules": [
      { "id": "pathguide", "route": "/navigate", "enabled": true },
      { "id": "night_vision", "route": "/navigate?mode=ON", "enabled": true },
      { "id": "object_detection", "route": "/objects", "enabled": true },
      { "id": "vision_aid", "route": "/vision", "enabled": true },
      { "id": "queue_detector", "route": "/queue", "enabled": true },
      { "id": "optima_vision", "route": "/camera-check", "enabled": true },
      { "id": "staircase", "route": "/staircase", "enabled": true }
    ],
    "sos": {
      "countdownSeconds": 5,
      "cooldownSeconds": 60,
      "channelsConfigured": ["n8n", "twilio_whatsapp"]
    },
    "wsEndpoints": {
      "cameraQuality": "/ws/v2/cv/camera-quality",
      "staircaseHazard": "/ws/v2/cv/staircase"
    }
  }
}
```
> **Security Note:** Never expose `n8n` webhook URLs or Twilio secrets to the browser. The client calls `POST /api/v2/sos/trigger` on `core-platform-service`, which owns server-side dispatch.

**`GET /api/v2/health/aggregate` — Response `200`:**
```json
{
  "success": true,
  "data": {
    "core": "UP",
    "postgres": "UP",
    "redis": "UP",
    "services": {
      "voice-intent-service": { "status": "UP", "circuitState": "CLOSED", "latencyMs": 12 },
      "vision-reasoning-service": { "status": "DEGRADED", "circuitState": "OPEN", "latencyMs": null },
      "cv-hazard-service": { "status": "UP", "circuitState": "CLOSED", "latencyMs": 8 }
    }
  }
}
```

### 4.2 Profile & Preferences API

| Method | Path | Timeout Budget | Rate Limit |
| :--- | :--- | :---: | :--- |
| `GET` | `/api/v2/profiles/me` | `100 ms` | 60 req/min/device |
| `PUT` | `/api/v2/profiles/me` | `120 ms` | 30 req/min/device |
| `PATCH` | `/api/v2/profiles/me/preferences` | `100 ms` | 60 req/min/device |
| `DELETE` | `/api/v2/profiles/me` | `150 ms` | 5 req/min/device |

**`PUT /api/v2/profiles/me` — Request:**
```json
{
  "displayName": "Prem",
  "phoneNumber": "+919876543210",
  "preferredLanguage": "en",
  "autoDetectLanguage": true,
  "wakeWordEnabled": false,
  "speechRate": 1.0,
  "highContrast": false,
  "onboardingCompleted": true
}
```

**Response `200`:**
```json
{
  "success": true,
  "data": {
    "profileId": "3f4b2f80-1122-4a8e-9b1f-0c1122334455",
    "deviceId": "dev_9d8c7b6a",
    "displayName": "Prem",
    "phoneNumber": "+919876543210",
    "preferredLanguage": "en",
    "autoDetectLanguage": true,
    "wakeWordEnabled": false,
    "speechRate": 1.0,
    "highContrast": false,
    "onboardingCompleted": true,
    "profileVersion": 1,
    "updatedAt": "2026-12-19T09:40:00Z"
  }
}
```

### 4.3 Emergency Contacts API

| Method | Path | Timeout Budget | Rate Limit |
| :--- | :--- | :---: | :--- |
| `GET` | `/api/v2/profiles/me/contacts` | `100 ms` | 60 req/min/device |
| `POST` | `/api/v2/profiles/me/contacts` | `120 ms` | 20 req/min/device |
| `PUT` | `/api/v2/profiles/me/contacts/{contactId}` | `120 ms` | 20 req/min/device |
| `DELETE` | `/api/v2/profiles/me/contacts/{contactId}` | `100 ms` | 20 req/min/device |

**`POST /api/v2/profiles/me/contacts` — Request:**
```json
{
  "contactName": "Dr. Rajesh Sharma",
  "phoneE164": "+916304982511",
  "relationship": "Family Doctor",
  "priorityOrder": 1,
  "isTestContact": false
}
```

**Validation Rules:** `phoneE164` MUST match `^\+[1-9]\d{7,14}$`. `priorityOrder` ∈ `{1, 2}` (primary / secondary unique per profile).

**Response `201`:** Returns created contact object with `contactId`, `verified`, `createdAt`, `updatedAt`.

### 4.4 Emergency SOS API (Server-Side n8n Primary + Twilio WhatsApp Fallback)

| Method | Path | Timeout Budget | Rate Limit |
| :--- | :--- | :---: | :--- |
| `POST` | `/api/v2/sos/trigger` | `150 ms` ack (async dispatch ≤ `10 s`) | 10 req/min/IP + 60 s Redis cooldown/recipient |
| `GET` | `/api/v2/sos/events/{eventId}` | `80 ms` | 60 req/min/device |
| `GET` | `/api/v2/sos/events` | `120 ms` | 30 req/min/device |
| `POST` | `/api/v2/sos/webhooks/twilio-status` | `100 ms` | Signature-verified (`X-Twilio-Signature`) |

**`POST /api/v2/sos/trigger` — Request:**
```json
{
  "eventId": "sos_01J8X9Z4M2K8P5Q7R3T6V1W0N2",
  "triggerMethod": "voice",
  "triggerPhrase": "Hey Argus, help me",
  "language": "en",
  "testMode": false,
  "location": {
    "latitude": 17.385044,
    "longitude": 78.486671,
    "accuracyMeters": 14.5,
    "capturedAt": "2026-12-19T09:39:58Z"
  },
  "contactIds": ["7c1a..."]
}
```
> `triggerMethod`: `"manual" | "voice" | "shake" | "safe_test"`. `location` is nullable (never fabricated). If `contactIds` omitted, server loads active primary/secondary contacts from Postgres.

**Response `202 Accepted` (real/async) or `200 OK` (testMode / idempotent replay):**
```json
{
  "success": true,
  "data": {
    "eventId": "sos_01J8X9Z4M2K8P5Q7R3T6V1W0N2",
    "status": "ACCEPTED_FOR_DISPATCH",
    "testMode": false,
    "duplicateSuppressed": false,
    "hasLocation": true,
    "mapsUrl": "https://maps.google.com/?q=17.385044,78.486671",
    "dispatchPlan": {
      "primary": "n8n_webhook",
      "fallback": "twilio_whatsapp"
    },
    "emergencyHelpline": "112",
    "acceptedAt": "2026-12-19T09:40:00Z"
  }
}
```
> **Delivery Honesty Rule:** Never return `"DELIVERED"` until a provider callback confirms it. Initial states are `TEST_SIMULATED`, `ACCEPTED_BY_N8N`, `ACCEPTED_BY_TWILIO`, `FAILED`.

**Errors:** `400` invalid E.164/missing contacts · `409` `DUPLICATE_EVENT` (same `eventId`, mismatched hash) · `429` `SOS_COOLDOWN_ACTIVE` (with `Retry-After`) · `503` neither n8n nor Twilio configured.

### 4.5 Gateway WebSocket Ticket Endpoint

| Method | Path | Timeout Budget | Rate Limit |
| :--- | :--- | :---: | :--- |
| `POST` | `/api/v2/cv/ws-ticket` | `60 ms` | 30 req/min/device |

Issues a single-use 30 s Redis-backed ticket (`?ticket=<opaque>`) for connecting to `/ws/v2/cv/camera-quality` and `/ws/v2/cv/staircase`.

---

## 5. `voice-intent-service` (Python 3.11+ / FastAPI — Port `8001`)

| Method | Path | Gateway Proxy Path | Timeout Budget | Rate Limit |
| :--- | :--- | :--- | :---: | :--- |
| `GET` | `/health` | (internal) | `50 ms` | Unlimited |
| `POST` | `/v2/intent` | `/api/v2/voice/intent` | `150 ms` target (cache hit `<15 ms`; hard cap `4500 ms` text / `6000 ms` audio) | 30 req/min/IP |
| `POST` | `/v2/intent/text` | `/api/v2/voice/intent/text` | `150 ms` target (Gemini Flash-Lite; hard cap `3500 ms`) | 40 req/min/IP |

**`POST /v2/intent` — Request (`multipart/form-data` for zero-base64-bloat audio, or `application/json` for text):**
- **JSON (text fast path):**
```json
{
  "transcript": "How many people are in front of me?",
  "language": "en",
  "autoDetectLanguage": true,
  "userName": "Prem",
  "conversationHistory": [
    { "role": "user", "text": "What is on my desk?" },
    { "role": "assistant", "text": "There is a ceramic mug on the left." }
  ]
}
```
- **Multipart (audio path):** fields `audio` (binary file, max `3 MB`, MIME ∈ `audio/webm, audio/ogg, audio/mp4, audio/mpeg, audio/wav, audio/aac, audio/x-m4a`), `language`, `autoDetectLanguage`, `userName`, `conversationHistory` (JSON string).

**Response `200`:**
```json
{
  "success": true,
  "data": {
    "intent": "count_objects",
    "targetModule": "none",
    "visionMode": "scene",
    "visionPrompt": "Count how many people are standing in front of me.",
    "transcript": "How many people are in front of me?",
    "detectedLanguage": "en",
    "responseLanguage": "en",
    "confidence": 0.94,
    "response": "Checking the people ahead of you now.",
    "cacheHit": false,
    "provider": "gemini",
    "model": "gemini-3.5-flash-lite",
    "latencyMs": 138
  }
}
```
**Allowed Enums (canonical, including Staircase fix):**
- `intent`: `visual_question | describe_scene | count_objects | read_text | navigation | object_detection | queue_analysis | camera_check | night_vision | staircase_detection | general_question | language_switch | open_profile | clarification | cancel | sos_confirmation`
- `targetModule`: `none | pathguide | object_detection | vision_aid | queue_detector | optima_vision | night_vision | staircase`
- `visionMode`: `scene | medicine | document | navigation`
- `detectedLanguage` / `responseLanguage`: `en | te | hi`

**Safety Guards:**
1. `sos_confirmation` downgraded to `clarification` if `confidence < 0.75`.
2. Empty audio transcript forced to `clarification`.
3. Errors: `400` unsupported MIME / transcript > 500 chars · `413` audio > 3 MB · `422` `AUDIO_UNINTELLIGIBLE` (with `fallbackToSpeechTranscript: true`) · `502` `UPSTREAM_AI_ERROR` · `503` missing keys · `504` `UPSTREAM_TIMEOUT`.

---

## 6. `vision-reasoning-service` (Python 3.11+ / FastAPI — Port `8002`)

| Method | Path | Gateway Proxy Path | Timeout Budget | Rate Limit |
| :--- | :--- | :--- | :---: | :--- |
| `GET` | `/health` | (internal) | `50 ms` | Unlimited |
| `POST` | `/v2/analyze` | `/api/v2/vision/analyze` | `350 ms`–`1200 ms` target (VLM bound; hard cap `7000 ms`, hedge fallback at `1800 ms`) | 25 req/min/IP |

**`POST /v2/analyze` — Request (`multipart/form-data` preferred; JSON Data URL accepted up to `4 MB`):**
- `image`: JPEG/PNG/WebP (server resizes to max `800px` long edge, JPEG q=`82` before upstream send)
- `mode`: `"scene" | "medicine" | "document" | "navigation"`
- `customPrompt`: optional string (≤ `400` chars)
- `language`: `"en" | "te" | "hi"`
- `preferProvider`: `"gemini" | "nvidia"` (default `"gemini"`)
- `conversationHistory`: optional array (max 4 turns, sanitized)

**Response `200`:**
```json
{
  "success": true,
  "data": {
    "description": "Ahead in the center is a wooden chair. To your left is a doorway with no obstacles.",
    "mode": "scene",
    "language": "en",
    "provider": "gemini",
    "model": "gemini-3.5-flash-lite",
    "imageResizedTo": { "width": 800, "height": 450 },
    "latencyMs": 640
  }
}
```
> **Strict Safety Contract:** Unlike legacy `Visual Explanation/Visual Explanation/app.py`, **NO fabricated/demo medicine or navigation text** may ever be returned. On provider failure, return `502`/`504` with `success: false` so the frontend safely reports unavailability and triggers local COCO-SSD fallback if applicable.

**`GET /health` — Response `200`:**
Reports `geminiConfigured` AND `nvidiaConfigured` individually (`keyConfigured = geminiConfigured || nvidiaConfigured`).

---

## 7. `cv-hazard-service` (Python 3.11+ / FastAPI / OpenCV / ONNX Runtime — Port `8003`)

Stateless per-connection design (fixes legacy global `CameraQualityGate` singleton bug). All binary frames are raw JPEG bytes (no base64 JSON wrapper).

### 7.1 REST Endpoints

| Method | Path | Gateway Proxy Path | Timeout Budget | Rate Limit |
| :--- | :--- | :--- | :---: | :--- |
| `GET` | `/health` | (internal) | `50 ms` | Unlimited |
| `POST` | `/v2/camera-quality` | `/api/v2/cv/camera-quality` | `100 ms` target (`250 ms` cap) | 60 req/min/IP |
| `POST` | `/v2/staircase/classify` | `/api/v2/cv/staircase/classify` | `120 ms` target (`350 ms` cap; ONNX `<50 ms`) | 60 req/min/IP |

**`POST /v2/camera-quality` — Request:** `multipart/form-data` field `frame` (JPEG ≤ `512 KB`, ideal `320×240`).
**Response `200`:**
```json
{
  "success": true,
  "data": {
    "state": "clear",
    "qualityScore": 92,
    "brightness": 118.4,
    "blurScoreLaplacian": 164.2,
    "darkCellRatio": 0.04,
    "glareRatio": 0.01,
    "lockModules": false,
    "message": "Camera optical clarity optimal for AI vision.",
    "latencyMs": 14
  }
}
```
> `state`: `"clear" | "blurry" | "obstructed" | "black" | "low_light"`.

**`POST /v2/staircase/classify` — Request:** `multipart/form-data` fields `frame` (JPEG ≤ `512 KB`, `224–448px`), `language` (`en|te|hi`), `allowVlmVerify` (`boolean`, default `false`).
**Response `200`:**
```json
{
  "success": true,
  "data": {
    "stairsDetected": true,
    "direction": "downstairs",
    "position": "ahead",
    "confidence": 0.87,
    "status": "observed",
    "source": "onnx_local",
    "observation": "Stairs may be going down ahead. Stop and check.",
    "latencyMs": 38
  }
}
```
> `status`: `"observed" | "not_detected" | "uncertain" | "unavailable"`. `source`: `"onnx_local" | "vlm_verified"`. `direction`: `"upstairs" | "downstairs" | "unknown" | null`.

### 7.2 WebSocket Streaming Endpoints (Binary Frame Protocol)

| Protocol | Internal Path | Gateway Proxy Path | Auth | Client Frame Format | Target Round-Trip |
| :--- | :--- | :--- | :--- | :--- | :---: |
| `WS` | `/ws/v2/cv/camera-quality` | `/ws/v2/cv/camera-quality?ticket=...` | 30s single-use ticket | Binary JPEG (`≤ 256 KB`) | `< 40 ms` |
| `WS` | `/ws/v2/cv/staircase` | `/ws/v2/cv/staircase?ticket=...` | 30s single-use ticket | Binary JPEG (`≤ 256 KB`) | `< 80 ms` |

**Server → Client JSON Message (same schema as REST `data`, plus `seq` & `stateChanged`):**
```json
{
  "seq": 42,
  "type": "camera_quality_result",
  "stateChanged": true,
  "payload": {
    "state": "blurry",
    "qualityScore": 38,
    "brightness": 102.0,
    "blurScoreLaplacian": 41.3,
    "darkCellRatio": 0.08,
    "glareRatio": 0.0,
    "lockModules": true,
    "message": "Camera focus is blurry or out of position.",
    "latencyMs": 12
  }
}
```
**Backpressure & Disconnect Rules:**
- Max 1 in-flight inference frame per WebSocket session; older unread frames are dropped (latest-frame-wins).
- Heartbeat ping/pong every `20 s`; close idle connections after `60 s` with code `1000`.
- Per-session state object lives strictly inside the coroutine scope (zero global mutable state).
- Oversized binary frame (`> 512 KB`) closes/rejects with error frame `{ "code": "PAYLOAD_TOO_LARGE" }` without affecting other sessions.
