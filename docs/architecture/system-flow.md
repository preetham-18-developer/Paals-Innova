# SmartNav v2 (Argus AI) — System Flow Diagrams

> **Phase 1 Blueprint** · Base path: `e:\Argus\SmartNav-v2\docs\architecture\system-flow.md`

## 1. High-Level Hybrid Architecture

```mermaid
flowchart LR
    subgraph CLIENT["Unified Frontend (frontend/ — Vite + React/TS SPA)"]
        UI["Hub / Vision / Navigate / Objects / Queue / CameraCheck / Staircase"]
        AFE["AdaptiveFrameEngine (Motion-Gated Ring Buffer)"]
        WW["TF.js COCO-SSD Web Worker"]
        UI --> AFE --> WW
    end

    subgraph JAVA["core-platform-service (Java 21 / Spring Boot 3 :8080)"]
        GW["API Gateway + CORS + Rate Limit + WS Proxy"]
        R4J["Resilience4j (CircuitBreaker + Bulkhead + TimeLimiter)"]
        PROF["Profile & Contacts Module"]
        SOS["SOS Orchestrator (Async Dispatcher)"]
        GW --> R4J
        GW --> PROF
        GW --> SOS
    end

    subgraph DATA["Data & Coordination Tier"]
        PG[("PostgreSQL 16 (profiles, contacts, sos_events)")]
        RD[("Redis 7 (cooldown, idemp, RL, intent cache, WS tickets)")]
    end

    subgraph PY["Isolated Python 3.11+ FastAPI Microservices (Internal Network)"]
        VOICE["voice-intent-service (:8001)"]
        VISION["vision-reasoning-service (:8002)"]
        CV["cv-hazard-service (:8003 OpenCV + ONNX)"]
    end

    subgraph EXT["External APIs"]
        GEMINI["Google Gemini API (3.5-flash-lite / 3.5-flash)"]
        NVIDIA["NVIDIA NIM (nemotron-3.5-super-vl-120b)"]
        N8N["n8n Cloud SOS Webhook (Primary)"]
        TWILIO["Twilio WhatsApp API (Fallback)"]
    end

    UI -- "HTTPS REST" --> GW
    AFE -- "WSS Binary JPEG Frames" --> GW
    GW -- "Redis Lua RL & WS Tickets" --> RD
    PROF --> PG
    PROF --> RD
    SOS --> PG
    SOS --> RD

    R4J -- "HTTP/2 + Internal Token" --> VOICE
    R4J -- "HTTP/2 + Multipart Image" --> VISION
    R4J -- "HTTP/WS + Binary JPEG" --> CV

    VOICE --> RD
    VOICE --> GEMINI
    VOICE -. "text fallback" .-> NVIDIA
    VISION --> GEMINI
    VISION -. "hedged fallback" .-> NVIDIA
    CV -. "optional ambiguous verify" .-> NVIDIA

    SOS -- "1. Primary" --> N8N
    SOS -. "2. Auto Fallback" .-> TWILIO
```

## 2. Emergency SOS Flow (Fast Ack + n8n Primary → Twilio Fallback)

```mermaid
sequenceDiagram
    participant U as Frontend (SosModal)
    participant GW as core-platform-service
    participant R as Redis 7
    participant DB as PostgreSQL 16
    participant N as n8n Webhook
    participant T as Twilio WhatsApp

    U->>GW: "POST /api/v2/sos/trigger (eventId, GPS, triggerMethod)"
    GW->>R: "Check rate limit (10/min) + SET idemp & cooldown (60s NX)"
    alt Cooldown active (live mode)
        R-->>GW: "Exists (TTL=42s)"
        GW-->>U: "429 SOS_COOLDOWN_ACTIVE (Retry-After: 42)"
    else Accepted
        GW->>DB: "INSERT sos_events (status=PENDING_DISPATCH, UNIQUE event_id)"
        GW-->>U: "202 Accepted (~55 ms) + Dial 112 fallback info"
        par Async Dispatch Worker
            GW->>N: "POST webhook (4s timeout)"
            alt n8n succeeds (2xx)
                N-->>GW: "200 Accepted"
                GW->>DB: "UPDATE status=ACCEPTED_BY_N8N"
            else n8n timeout / 5xx / breaker OPEN
                GW->>T: "POST Messages.json (5s timeout)"
                alt Twilio succeeds (2xx)
                    T-->>GW: "201 queued (sid)"
                    GW->>DB: "UPDATE status=ACCEPTED_BY_TWILIO, fallback_attempted=true"
                else Both fail
                    GW->>DB: "UPDATE status=FAILED (eligible for retry)"
                end
            end
        end
    end
```

## 3. Inline Voice → Vision Fast Path & AI Fallback

```mermaid
sequenceDiagram
    participant U as Frontend (Hub + CameraSession)
    participant GW as core-platform-service
    participant VI as voice-intent-service
    participant R as Redis 7
    participant VR as vision-reasoning-service
    participant G as Gemini 3.5-flash-lite

    U->>GW: "POST /api/v2/voice/intent (audio or text)"
    GW->>VI: "Forward via voiceIntentCB (4.5s/6.5s limit)"
    VI->>R: "Lookup intent cache (text path only)"
    alt Cache Hit (<15 ms)
        R-->>VI: "Cached Intent JSON"
    else Cache Miss
        VI->>G: "HTTP/2 generateContent (structured JSON)"
        alt Gemini UP
            G-->>VI: "Intent (e.g. visual_question)"
        else Voice service OPEN / 5xx
            GW-->>U: "503 CIRCUIT_OPEN"
            U->>U: "Local regex intent fallback (SOS/nav still work)"
        end
    end
    VI-->>GW: "Validated Intent JSON"
    GW-->>U: "200 Intent Response"
    opt Inline visual intent (visual_question / describe_scene / read_text)
        U->>GW: "POST /api/v2/vision/analyze (multipart JPEG <=800px)"
        GW->>VR: "Forward via visionReasoningCB (7.5s limit)"
        VR->>G: "HTTP/2 multimodal analyze (hedged NVIDIA at 1.8s)"
        G-->>VR: "Grounded spoken answer"
        VR-->>U: "200 Description (never fabricated)"
    end
```

## 4. Adaptive Motion-Gated CV Hazard Streaming (WebSocket)

```mermaid
sequenceDiagram
    participant U as Frontend (AdaptiveFrameEngine)
    participant GW as core-platform-service
    participant R as Redis 7
    participant CV as cv-hazard-service (OpenCV + ONNX)

    U->>GW: "POST /api/v2/cv/ws-ticket"
    GW->>R: "SET smartnav:v2:ws:ticket:{tok} (TTL 30s)"
    GW-->>U: "200 { ticket }"
    U->>GW: "WSS /ws/v2/cv/staircase?ticket={tok}"
    GW->>R: "GETDEL ticket (single-use)"
    GW->>CV: "Upgrade internal WS session (isolated state)"
    loop Only when motion delta > threshold AND inFlight == false
        U->>CV: "Binary JPEG frame (320x240, <=40 KB)"
        CV->>CV: "OpenCV decode + ONNX classify (25-45 ms)"
        CV-->>U: "JSON { seq, status, direction, confidence, latencyMs }"
    end
```

## 5. Core Database Entity-Relationship Diagram

```mermaid
erDiagram
    user_profiles ||--o{ emergency_contacts : "has 0..2 active"
    user_profiles ||--o{ sos_events : "triggers"
    emergency_contacts ||--o{ sos_events : "receives"

    user_profiles {
        uuid id PK
        varchar device_id UK
        varchar external_auth_sub UK
        varchar display_name
        varchar phone_e164
        language_code preferred_language
        boolean auto_detect_language
        boolean wake_word_enabled
        numeric speech_rate
        boolean onboarding_completed
        timestamptz updated_at
    }

    emergency_contacts {
        uuid id PK
        uuid profile_id FK
        varchar contact_name
        varchar phone_e164
        varchar relationship
        smallint priority_order
        boolean is_test_contact
        boolean is_active
    }

    sos_events {
        uuid id PK
        varchar event_id UK
        char payload_sha256
        uuid profile_id FK
        uuid contact_id FK
        varchar recipient_phone_e164
        sos_trigger_method trigger_method
        sos_event_status status
        sos_channel channel_used
        boolean fallback_attempted
        varchar provider_message_id
        double latitude
        double longitude
        boolean test_mode
        timestamptz created_at
    }
```
