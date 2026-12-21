from __future__ import annotations

import json
import os
from unittest.mock import AsyncMock, patch

from fastapi.testclient import TestClient

from app.intent_core import (
    ALLOWED_INTENTS,
    ALLOWED_MODULES,
    build_text_cache_key,
    is_cacheable_intent,
    validate_intent_payload,
)
from app.main import app


def test_staircase_intent_and_module_included():
    assert "staircase_detection" in ALLOWED_INTENTS
    assert "staircase" in ALLOWED_MODULES
    result = validate_intent_payload(
        {
            "intent": "staircase_detection",
            "transcript": "Are there stairs ahead?",
            "detectedLanguage": "en",
            "responseLanguage": "en",
            "confidence": 0.91,
            "response": "Opening staircase detection.",
        }
    )
    assert result["targetModule"] == "staircase"


def test_sos_downgraded_on_low_confidence_and_never_cached():
    low = validate_intent_payload(
        {"intent": "sos_confirmation", "confidence": 0.4, "transcript": "help", "response": "Triggering?"}
    )
    assert low["intent"] == "clarification"
    assert not is_cacheable_intent({"intent": "sos_confirmation", "confidence": 0.99})
    assert is_cacheable_intent({"intent": "navigation", "confidence": 0.92})


def test_health_reports_actual_configured_providers(monkeypatch):
    monkeypatch.setenv("GEMINI_API_KEY", "test-gemini-key")
    monkeypatch.delenv("NVIDIA_API_KEY", raising=False)
    with TestClient(app) as client:
        resp = client.get("/health")
        assert resp.status_code == 200
        body = resp.json()
        assert body["geminiConfigured"] is True
        assert body["nvidiaConfigured"] is False
        assert body["keyConfigured"] is True
        assert body["primaryModel"] == "gemini-3.5-flash-lite"


def test_text_intent_uses_gemini_primary_and_caches_in_redis(monkeypatch):
    monkeypatch.setenv("GEMINI_API_KEY", "test-gemini-key")
    monkeypatch.delenv("NVIDIA_API_KEY", raising=False)

    fake_redis = AsyncMock()
    fake_redis.get.return_value = None
    fake_redis.set.return_value = True

    gemini_json = json.dumps({
        "intent": "staircase_detection",
        "transcript": "check stairs",
        "detectedLanguage": "en",
        "responseLanguage": "en",
        "targetModule": "staircase",
        "visionMode": "navigation",
        "visionPrompt": "check stairs",
        "confidence": 0.95,
        "response": "Opening staircase detection.",
    })

    with patch("app.main._call_gemini", new=AsyncMock(return_value=json.loads(gemini_json))):
        with TestClient(app) as client:
            app.state.redis = fake_redis
            resp = client.post("/api/voice-intent", json={"transcript": "check stairs", "language": "en"})
            assert resp.status_code == 200
            data = resp.json()["data"]
            assert data["intent"] == "staircase_detection"
            assert data["model"] == "gemini-3.5-flash-lite"
            assert data["cacheHit"] is False
            fake_redis.set.assert_awaited_once()
