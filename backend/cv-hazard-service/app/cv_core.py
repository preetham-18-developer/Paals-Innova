"""Pure stateless OpenCV optical clarity & ONNX Runtime staircase classifier."""

from __future__ import annotations

import os
import time
from typing import Any

import cv2
import numpy as np

try:
    import onnxruntime as ort
except ImportError:  # pragma: no cover
    ort = None  # type: ignore

MAX_FRAME_BYTES = 512 * 1024
STAIRCASE_LABELS = ("none", "upstairs", "downstairs")

OBSERVATION_TEXT = {
    "en": {
        "upstairs": "Stairs may be going up ahead. Stop and check.",
        "downstairs": "Stairs may be going down ahead. Stop and check.",
        "none": "No stairs detected in this view.",
        "uncertain": "Stair detection confidence is low. Check carefully.",
        "unavailable": "Staircase ONNX model is not mounted. Do not rely on it.",
    },
    "te": {
        "upstairs": "ముందు పైకి వెళ్లే మెట్లు ఉండవచ్చు. ఆగి తనిఖీ చేయండి.",
        "downstairs": "ముందు కిందికి వెళ్లే మెట్లు ఉండవచ్చు. ఆగి తనిఖీ చేయండి.",
        "none": "ఈ దృశ్యంలో మెట్లు గుర్తించబడలేదు.",
        "uncertain": "మెట్ల గుర్తింపు స్పష్టంగా లేదు. జాగ్రత్తగా తనిఖీ చేయండి.",
        "unavailable": "మెట్ల ONNX మోడల్ అందుబాటులో లేదు. దీనిపై ఆధారపడవద్దు.",
    },
    "hi": {
        "upstairs": "आगे ऊपर जाने वाली सीढ़ियाँ हो सकती हैं। रुककर जांचें।",
        "downstairs": "आगे नीचे जाने वाली सीढ़ियाँ हो सकती हैं। रुककर जांचें।",
        "none": "इस दृश्य में कोई सीढ़ी नहीं मिली।",
        "uncertain": "सीढ़ी पहचान का विश्वास कम है। सावधानी से जांचें।",
        "unavailable": "सीढ़ी ONNX मॉडल उपलब्ध नहीं है। इस पर निर्भर न रहें।",
    },
}


def normalize_lang(raw: str | None) -> str:
    val = (raw or "en").lower().strip()
    if val.startswith("te"):
        return "te"
    if val.startswith("hi"):
        return "hi"
    return "en"


def decode_jpeg_frame(frame_bytes: bytes) -> np.ndarray:
    if not frame_bytes:
        raise ValueError("Empty frame payload.")
    if len(frame_bytes) > MAX_FRAME_BYTES:
        raise OverflowError("Frame exceeds 512 KB limit.")
    arr = np.frombuffer(frame_bytes, dtype=np.uint8)
    bgr = cv2.imdecode(arr, cv2.IMREAD_COLOR)
    if bgr is None or bgr.size == 0:
        raise ValueError("Corrupted or unsupported image frame.")
    return bgr


def analyze_camera_quality_frame(frame_bytes: bytes) -> dict[str, Any]:
    """
    Completely stateless optical quality inspection (no global mutable singleton).
    Checks brightness, dark-cell lens obstruction, glare, and Laplacian blur.
    """
    started = time.perf_counter()
    bgr = decode_jpeg_frame(frame_bytes)

    # Downscale to bounded working size for consistent sub-15ms scoring
    h, w = bgr.shape[:2]
    if max(w, h) > 320:
        scale = 320.0 / max(w, h)
        bgr = cv2.resize(bgr, (max(1, int(w * scale)), max(1, int(h * scale))), interpolation=cv2.INTER_AREA)

    gray = cv2.cvtColor(bgr, cv2.COLOR_BGR2GRAY)
    brightness = float(np.mean(gray))
    laplacian_var = float(cv2.Laplacian(gray, cv2.CV_64F).var())

    mini = cv2.resize(gray, (10, 10), interpolation=cv2.INTER_AREA)
    dark_cell_ratio = float(np.sum(mini < 45)) / 100.0
    glare_ratio = float(np.mean(gray >= 245))

    if brightness < 25.0:
        state = "black"
        quality_score = max(5, int(brightness))
        lock_modules = True
        message = "Camera vision completely blocked or covered."
    elif dark_cell_ratio > 0.45:
        state = "obstructed"
        quality_score = min(45, max(15, int(brightness * 0.6)))
        lock_modules = True
        message = "Camera lens appears partially covered or obstructed."
    elif glare_ratio > 0.35:
        state = "blurry"
        quality_score = max(25, int(70 - glare_ratio * 60))
        lock_modules = True
        message = "Excessive lens glare detected. Adjust angle."
    elif laplacian_var < 70.0:
        state = "blurry"
        quality_score = min(65, max(25, int(laplacian_var * 0.75)))
        lock_modules = True
        message = "Camera focus is blurry or out of position."
    elif brightness < 50.0:
        state = "low_light"
        quality_score = max(55, min(80, int(45 + brightness * 0.6)))
        lock_modules = False
        message = "Low light detected. Consider enabling Night Vision."
    else:
        state = "clear"
        quality_score = min(99, max(85, int(85 + (brightness / 255.0) * 14)))
        lock_modules = False
        message = "Camera optical clarity optimal for AI vision."

    latency_ms = round((time.perf_counter() - started) * 1000, 1)
    return {
        "state": state,
        "qualityScore": quality_score,
        "brightness": round(brightness, 1),
        "blurScoreLaplacian": round(laplacian_var, 1),
        "darkCellRatio": round(dark_cell_ratio, 2),
        "glareRatio": round(glare_ratio, 2),
        "lockModules": lock_modules,
        "message": message,
        "latencyMs": latency_ms,
    }


def _softmax(logits: np.ndarray) -> np.ndarray:
    shifted = logits - np.max(logits)
    exp = np.exp(shifted)
    return exp / np.sum(exp)


class StaircaseOnnxRunner:
    """Thread-safe wrapper around an optional local ONNX staircase classifier."""

    def __init__(self, model_path: str | None = None, input_size: int = 224, confidence_threshold: float = 0.60) -> None:
        self.model_path = (model_path or "").strip()
        self.input_size = input_size
        self.confidence_threshold = confidence_threshold
        self.session: Any = None
        self.input_name: str = ""
        self.load_error: str | None = None
        self._load()

    def _load(self) -> None:
        if not self.model_path or not os.path.isfile(self.model_path):
            self.load_error = "ONNX model file not mounted."
            return
        if ort is None:
            self.load_error = "onnxruntime is not installed."
            return
        try:
            providers = ["CPUExecutionProvider"]
            self.session = ort.InferenceSession(self.model_path, providers=providers)
            self.input_name = self.session.get_inputs()[0].name
        except Exception as exc:
            self.session = None
            self.load_error = str(exc)

    @property
    def is_ready(self) -> bool:
        return self.session is not None

    def classify(self, frame_bytes: bytes, language: str = "en") -> dict[str, Any]:
        started = time.perf_counter()
        lang = normalize_lang(language)
        msgs = OBSERVATION_TEXT[lang]

        # Validate frame even if model isn't mounted
        bgr = decode_jpeg_frame(frame_bytes)

        if not self.is_ready:
            latency_ms = round((time.perf_counter() - started) * 1000, 1)
            return {
                "stairsDetected": False,
                "direction": None,
                "position": None,
                "confidence": None,
                "status": "unavailable",
                "source": "model_not_mounted",
                "observation": msgs["unavailable"],
                "latencyMs": latency_ms,
            }

        rgb = cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB)
        resized = cv2.resize(rgb, (self.input_size, self.input_size), interpolation=cv2.INTER_AREA)
        tensor = (resized.astype(np.float32) / 255.0).transpose(2, 0, 1)[None, ...]
        raw_out = self.session.run(None, {self.input_name: tensor})[0]
        probs = _softmax(np.asarray(raw_out, dtype=np.float32).reshape(-1))
        best_idx = int(np.argmax(probs))
        best_conf = round(float(probs[best_idx]), 4)
        label = STAIRCASE_LABELS[best_idx] if best_idx < len(STAIRCASE_LABELS) else "none"

        if best_conf < self.confidence_threshold:
            status = "uncertain"
            stairs_detected = False
            direction = "unknown"
            position = None
            observation = msgs["uncertain"]
        elif label == "none":
            status = "not_detected"
            stairs_detected = False
            direction = None
            position = None
            observation = msgs["none"]
        else:
            status = "observed"
            stairs_detected = True
            direction = label
            position = "ahead"
            observation = msgs[label]

        latency_ms = round((time.perf_counter() - started) * 1000, 1)
        return {
            "stairsDetected": stairs_detected,
            "direction": direction,
            "position": position,
            "confidence": best_conf,
            "status": status,
            "source": "onnx_local",
            "observation": observation,
            "latencyMs": latency_ms,
        }
