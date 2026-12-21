from __future__ import annotations

import json
from unittest.mock import AsyncMock

import cv2
import numpy as np
from fastapi.testclient import TestClient

from app.cv_core import StaircaseOnnxRunner, analyze_camera_quality_frame
from app.main import app


def _encode_jpeg(img: np.ndarray) -> bytes:
    ok, buf = cv2.imencode(".jpg", img, [int(cv2.IMWRITE_JPEG_QUALITY), 85])
    assert ok
    return buf.tobytes()


def test_camera_quality_detects_black_and_clear_frames_statelessly():
    black = _encode_jpeg(np.zeros((160, 120, 3), dtype=np.uint8))
    res_black = analyze_camera_quality_frame(black)
    assert res_black["state"] == "black"
    assert res_black["lockModules"] is True

    # High-contrast checkerboard yields strong Laplacian variance
    board = np.zeros((240, 320, 3), dtype=np.uint8)
    for y in range(0, 240, 16):
        for x in range(0, 320, 16):
            if ((x // 16) + (y // 16)) % 2 == 0:
                board[y : y + 16, x : x + 16] = 220
            else:
                board[y : y + 16, x : x + 16] = 80
    res_clear = analyze_camera_quality_frame(_encode_jpeg(board))
    assert res_clear["state"] == "clear"
    assert res_clear["lockModules"] is False
    assert res_clear["blurScoreLaplacian"] > 70.0


def test_staircase_unmounted_model_reports_honest_unavailable():
    runner = StaircaseOnnxRunner(model_path="/nonexistent/staircase.onnx")
    assert runner.is_ready is False
    frame = _encode_jpeg(np.full((224, 224, 3), 120, dtype=np.uint8))
    res = runner.classify(frame, language="en")
    assert res["status"] == "unavailable"
    assert res["stairsDetected"] is False
    assert res["confidence"] is None
    assert res["source"] == "model_not_mounted"


def test_ws_cv_check_validates_single_use_redis_ticket():
    fake_redis = AsyncMock()
    fake_redis.getdel.return_value = json.dumps({"deviceId": "dev-1", "scope": "camera_quality"})

    frame = _encode_jpeg(np.zeros((120, 160, 3), dtype=np.uint8))
    with TestClient(app) as client:
        app.state.redis = fake_redis
        with client.websocket_connect("/ws/cv-check?ticket=wst_valid") as ws:
            ws.send_bytes(frame)
            msg = ws.receive_json()
            assert msg["seq"] == 1
            assert msg["type"] == "camera_quality_result"
            assert msg["stateChanged"] is True
            assert msg["payload"]["state"] == "black"
    fake_redis.getdel.assert_awaited_once_with("smartnav:v2:ws:ticket:wst_valid")
