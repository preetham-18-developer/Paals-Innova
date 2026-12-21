from __future__ import annotations

import base64
import io
from unittest.mock import AsyncMock, patch

import httpx
from fastapi.testclient import TestClient
from PIL import Image

from app.image_ops import compress_image_to_jpeg
from app.main import app


def _make_sample_jpeg(width: int = 1280, height: int = 720) -> bytes:
    img = Image.new("RGB", (width, height), color=(120, 160, 200))
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=90)
    return buf.getvalue()


def test_compress_image_resizes_to_640_max_edge():
    raw = _make_sample_jpeg(1280, 720)
    out, w, h = compress_image_to_jpeg(raw)
    assert max(w, h) <= 640
    assert w == 640 and h == 360
    assert len(out) < len(raw)


def test_health_reports_gemini_only_accurately(monkeypatch):
    monkeypatch.setenv("GEMINI_API_KEY", "test-gem")
    monkeypatch.delenv("NVIDIA_API_KEY", raising=False)
    with TestClient(app) as client:
        resp = client.get("/health")
        assert resp.status_code == 200
        body = resp.json()
        assert body["geminiConfigured"] is True
        assert body["nvidiaConfigured"] is False
        assert body["keyConfigured"] is True


def test_provider_failure_returns_honest_502_never_fake_demo(monkeypatch):
    monkeypatch.setenv("GEMINI_API_KEY", "test-gem")
    monkeypatch.delenv("NVIDIA_API_KEY", raising=False)
    b64 = base64.b64encode(_make_sample_jpeg(320, 240)).decode("ascii")
    data_url = f"data:image/jpeg;base64,{b64}"

    with patch("app.main._call_gemini_vision", new=AsyncMock(side_effect=RuntimeError("upstream boom"))):
        with TestClient(app) as client:
            resp = client.post("/api/vision", json={"image": data_url, "mode": "medicine"})
            assert resp.status_code == 502
            body = resp.json()
            assert body["success"] is False
            assert body["error"]["code"] == "UPSTREAM_AI_ERROR"
            assert "paracetamol" not in str(body).lower()


def test_provider_timeout_returns_504(monkeypatch):
    monkeypatch.setenv("GEMINI_API_KEY", "test-gem")
    monkeypatch.delenv("NVIDIA_API_KEY", raising=False)
    b64 = base64.b64encode(_make_sample_jpeg(320, 240)).decode("ascii")
    data_url = f"data:image/jpeg;base64,{b64}"

    with patch("app.main._call_gemini_vision", new=AsyncMock(side_effect=httpx.ReadTimeout("timeout"))):
        with TestClient(app) as client:
            resp = client.post("/api/vision", json={"image": data_url, "mode": "scene"})
            assert resp.status_code == 504
            assert resp.json()["error"]["code"] == "UPSTREAM_TIMEOUT"
