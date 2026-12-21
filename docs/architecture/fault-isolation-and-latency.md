# SmartNav v2 (Argus AI) — Fault-Isolation & Latency Budget

> **Phase 1 Blueprint** · Base path: `e:\Argus\SmartNav-v2\docs\architecture\fault-isolation-and-latency.md`
>
> Goal: Drive steady-state p95 latency from ~200 ms+ down to **100–150 ms** for core platform, text-intent, and CV hazard calls, while guaranteeing that **Profiles, Emergency SOS, and Client-Side Navigation stay 100% online** if any or all Python AI services crash.

---

## 1. End-to-End Latency Budget Breakdown

### A. Core Platform APIs (`GET/PUT /api/v2/profiles/*`, `GET /api/v2/config`)
**Target: ≤ 100 ms (p95) · Cache Hit: ≤ 15 ms**

| Hop | Budget | Optimization vs. v1 |
| :--- | :---: | :--- |
| TLS + Gateway ingress + CORS | `10 ms` | Keep-alive HTTP/2, static regex allowlist |
| Redis sliding-window rate limit (Lua) | `5 ms` | Single atomic RTT (replaces non-shared in-memory `Map`) |
| Redis profile/config read-through | `5 ms` | Eliminates 600 ms `localStorage` polling & repeated config fetches |
| PostgreSQL R2DBC/Hikari read/write (cache miss) | `25 ms` | Indexed `device_id`, `profile_id`; connection pool warmed at boot |
| JSON serialization & egress | `5 ms` | Lightweight DTOs, gzip/br disabled for < 1 KB payloads |
| **Total (cache hit / miss)** | **`25 ms` / `50 ms`** | **Well under 100 ms target** |

### B. Emergency SOS Acknowledgement (`POST /api/v2/sos/trigger`)
**Target Ack: ≤ 150 ms (p95) · External Dispatch (Async): ≤ 10,000 ms**

| Hop | Budget | Optimization vs. v1 |
| :--- | :---: | :--- |
| Gateway ingress + Redis rate limit | `15 ms` | Zero blocking `/api/config` pre-flight fetch (eliminates 80–1,200 ms v1 hop) |
| Redis idempotency + 60s cooldown (`SET NX EX 60`) | `5 ms` | Atomic multi-replica duplicate guard |
| PostgreSQL `INSERT sos_events` (`PENDING_DISPATCH`) | `25 ms` | Single indexed write; contacts loaded from Redis cache |
| Enqueue async dispatch worker + return `202 Accepted` | `10 ms` | User receives immediate audio confirmation while n8n/Twilio run in background |
| **Total Client Ack** | **`55 ms`** | **Down from 200–1,200+ ms blocking path** |
| *Async Background:* n8n Webhook POST | `≤ 4,000 ms` | Fails fast into Twilio fallback on timeout/5xx/4xx |
| *Async Fallback:* Twilio WhatsApp POST | `≤ 5,000 ms` | Executed automatically if n8n fails or circuit is open |

### C. Voice Intent Classification — Text Fast Path (`POST /api/v2/voice/intent/text`)
**Target: ≤ 150 ms (cache hit `< 25 ms`) · Audio Path Cap: `6,000 ms`**

| Hop | Budget | Optimization vs. v1 |
| :--- | :---: | :--- |
| Gateway ingress + Redis RL + WS/HTTP proxy | `15 ms` | Persistent WebClient Netty connection pool (`keep-alive`) |
| Redis intent cache lookup (normalized text + lang) | `5 ms` | Instant `< 25 ms` hit for common navigation/control phrases |
| `voice-intent-service` Gemini `3.5-flash-lite` (HTTP/2) | `90–120 ms` (target) | Reorders `flash-lite` ahead of `flash` (fixes v1 reversal); persistent `httpx.AsyncClient(http2=True)` |
| Schema validation & response | `10 ms` | Pydantic v2 validation; strict enum enforcement |
| **Total (cache hit / warm miss)** | **`20 ms` / `120–150 ms`** | **Hard timeout `3,500 ms` text / `6,000 ms` audio** |

> **Honest External-AI Caveat:** Cold LLM responses and multi-second audio uploads over mobile networks can exceed 150 ms due to upstream provider inference. The `100–150 ms` budget applies to cached intents, gateway routing, core CRUD, CV endpoints, and warm fast-path calls; upstream timeouts cap worst-case tail latency.

### D. CV Hazard Service (`camera-quality` & `staircase` via WebSocket)
**Target: `< 40 ms` camera quality · `< 80 ms` staircase classification**

| Hop | Budget | Optimization vs. v1 |
| :--- | :---: | :--- |
| Binary JPEG frame transfer (`320×240`, ≤ 40 KB) | `8–15 ms` | Eliminates ~33% base64 JSON bloat & HTTP handshake overhead |
| OpenCV decode + brightness/glare/Laplacian blur | `10–15 ms` | Downscaled frame; C++ SIMD OpenCV; zero global lock |
| ONNX Runtime staircase inference (`224×224`, CPU/FP16) | `25–45 ms` | Replaces 1,800 ms–15 s cloud 120B VLM polling loop |
| JSON emit back over open WebSocket | `5 ms` | Latest-frame-wins backpressure (no queue buildup) |
| **Total Camera Quality / Staircase** | **`23–35 ms` / `48–80 ms`** | **100× faster than v1 cloud staircase polling** |

### E. Vision Reasoning (`POST /api/v2/vision/analyze`)
**Target: `350–900 ms` typical (hard cap `7,000 ms`)**

| Hop | Budget | Optimization vs. v1 |
| :--- | :---: | :--- |
| Multipart binary image upload (640–800 px JPEG q=80) | `40–100 ms` | Cuts v1 payload cap from `14 MB` JSON down to `4 MB` multipart |
| Server-side Pillow validate & resize (only if > 800 px) | `15–25 ms` | Avoids bloated vision token counts |
| Primary `gemini-3.5-flash-lite` (HTTP/2) | `300–700 ms` | Default flipped from NVIDIA `120B` to Gemini Flash-Lite |
| **Hedged Fallback:** NVIDIA `nemotron-3.5-super-vl-120b` | Starts if primary > `1,800 ms` or fails | Eliminates serial `5.5s + 5.5s` wait |

### F. Frontend Adaptive Motion-Gated Camera Engine
- **Zero 30 FPS brute force:** Motion-delta thumbnail (`32×18` luminance diff) gates inference — idle scenes skip NN/CV calls completely.
- **Zero-copy ring buffer:** Pre-allocated canvas / `ImageBitmap` reuse eliminates GC spikes from `getImageData()` on 1280×720 frames.
- **Web Worker inference:** `coco-ssd` runs off the main UI thread so TTS, touch, and animations stay at 60 FPS (`< 16 ms` frame budget).

---

## 2. Resilience4j Circuit-Breaker & Bulkhead Rules (Java Gateway)

All outbound calls from `core-platform-service` execute inside isolated Resilience4j **CircuitBreaker + TimeLimiter + Bulkhead** instances. A failure storm in one Python AI service can **never** exhaust Netty event loops or starve SOS / Profile / Config threads.

| Resilience4j Instance | Sliding Window | Min Calls | Failure Rate Threshold | Slow Call Threshold | Wait in Open State | Half-Open Probes | Bulkhead Max Concurrent | TimeLimiter |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| `voiceIntentCB` | `COUNT_BASED (20)` | `10` | `50%` | `40% > 2,500 ms` | `20 s` | `3` | `30` | `4,500 ms` (text) / `6,500 ms` (audio) |
| `visionReasoningCB` | `COUNT_BASED (20)` | `10` | `50%` | `50% > 4,000 ms` | `30 s` | `2` | `15` | `7,500 ms` |
| `cvHazardCB` | `COUNT_BASED (30)` | `15` | `60%` | `50% > 300 ms` | `15 s` | `3` | `40` | `400 ms` |
| `sosN8nCB` | `COUNT_BASED (10)` | `5` | `50%` | `50% > 3,000 ms` | `30 s` | `2` | `20` | `4,000 ms` |
| `sosTwilioCB` | `COUNT_BASED (10)` | `5` | `50%` | `50% > 4,000 ms` | `30 s` | `2` | `20` | `5,000 ms` |

> **Retry Policy:** **ZERO** retries on non-idempotent AI calls (preserves latency budget). Only `sosN8nCB` / `sosTwilioCB` retry asynchronously with exponential backoff `[2s, 4s, 8s]` keyed by `sos_events.event_id`.

---

## 3. Graceful Degradation Matrix (Service Outage Impact)

| Failed Component | SOS Alerts | Profiles & Prefs | Client Navigation (`PathGuide` / `Objects` / `Queue`) | Fallback Behavior |
| :--- | :---: | :---: | :---: | :--- |
| **`voice-intent-service` DOWN** | **100% Online** | **100% Online** | **100% Online** | Gateway returns `503 CIRCUIT_OPEN` in `< 5 ms`; frontend falls back seamlessly to local multilingual regex command router (`companion-controller`) + direct tap UI + SOS button/shake trigger. |
| **`vision-reasoning-service` DOWN** | **100% Online** | **100% Online** | **100% Online** | Gateway returns `503 CIRCUIT_OPEN`; VisionAid honestly notifies user (no fake medical text!) and runs on-device Web Worker COCO-SSD fallback for basic object labels. |
| **`cv-hazard-service` DOWN** | **100% Online** | **100% Online** | **100% Online** | Camera Check falls back to local brightness/darkness canvas check with `"blur_unavailable"` warning; Staircase UI announces `"unavailable — use mobility cane"` (fails safe). |
| **n8n Webhook DOWN** | **100% Online** | **100% Online** | **100% Online** | `core-platform-service` immediately fails over to `twilio_whatsapp` channel, records `fallback_attempted = true`, and keeps `tel:112` button visible. |
| **Redis DOWN** | **Online (DB-backed)** | **Online (DB-backed)** | **100% Online** | `sos_events` UNIQUE `event_id` in PostgreSQL continues enforcing idempotency; Gateway uses bounded local Caffeine fallback rate limiter until Redis recovers. |
| **Both n8n & Twilio DOWN** | **Degraded (112 CTA)** | **100% Online** | **100% Online** | Persists `sos_events` as `FAILED` for retry, returns immediate alert instructing user to press **Dial 112**. |

---

## 4. Fault-Isolation Invariants
1. **No shared thread pools or sockets** between AI proxy routes and SOS/Profile routes.
2. **No cascading failures on startup:** `core-platform-service` marks itself **READY** even if Python AI containers are still warming up (`liveness`/`readiness` check only Postgres + Redis; AI services appear as `DEGRADED` in `/api/v2/health/aggregate`).
3. **Strict per-session isolation in Python CV:** No global mutable detector state; each WebSocket frame handler is pure/session-scoped.
4. **Honest failure semantics:** AI outages never emit fabricated safety or medication responses.
