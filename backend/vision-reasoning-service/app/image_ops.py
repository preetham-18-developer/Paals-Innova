"""Image compression and prompt helpers for vision-reasoning-service."""

from __future__ import annotations

import base64
import io
import re
from typing import Any

from PIL import Image, UnidentifiedImageError

MAX_IMAGE_BYTES = 4 * 1024 * 1024
MAX_IMAGE_DIM = 640
JPEG_QUALITY = 72

ALLOWED_MODES = frozenset({"scene", "medicine", "document", "ocr", "navigation"})


def compress_image_to_jpeg(raw_bytes: bytes, max_dim: int = MAX_IMAGE_DIM, quality: int = JPEG_QUALITY) -> tuple[bytes, int, int]:
    """Validates, converts to RGB, resizes to max_dim long edge, and encodes JPEG."""
    if not raw_bytes:
        raise ValueError("Image payload is empty.")
    if len(raw_bytes) > MAX_IMAGE_BYTES:
        raise OverflowError("Image exceeds 4 MB limit.")
    try:
        with Image.open(io.BytesIO(raw_bytes)) as img:
            rgb = img.convert("RGB") if img.mode != "RGB" else img.copy()
    except (UnidentifiedImageError, OSError) as exc:
        raise ValueError(f"Invalid or unsupported image data: {exc}") from exc

    if rgb.width > max_dim or rgb.height > max_dim:
        rgb.thumbnail((max_dim, max_dim), Image.Resampling.LANCZOS)

    out = io.BytesIO()
    rgb.save(out, format="JPEG", quality=quality, optimize=True)
    return out.getvalue(), rgb.width, rgb.height


def decode_data_url_image(data_url: str) -> bytes:
    text = (data_url or "").strip()
    if not text.startswith("data:image/"):
        raise ValueError("Image must be a valid data:image/... base64 Data URL.")
    try:
        _, b64_part = text.split(",", 1)
    except ValueError as exc:
        raise ValueError("Malformed image Data URL.") from exc
    if len(b64_part) > int(MAX_IMAGE_BYTES * 1.45):
        raise OverflowError("Image exceeds 4 MB limit.")
    try:
        return base64.b64decode(b64_part, validate=True)
    except Exception as exc:
        raise ValueError("Invalid base64 image encoding.") from exc


def normalize_language(raw: str | None) -> str:
    val = (raw or "en").lower().strip()
    if val.startswith("te"):
        return "te"
    if val.startswith("hi"):
        return "hi"
    return "en"


def build_prompt(mode: str, custom_prompt: str = "", language: str = "en", history: Any = None) -> str:
    clean_custom = (custom_prompt or "").strip()[:400]
    safe_mode = (mode or "scene").lower().strip()
    if safe_mode not in ALLOWED_MODES:
        safe_mode = "scene"

    if clean_custom:
        prompt = (
            "You are VisionAid AI, an assistive multimodal assistant for a blind user. "
            "Answer directly and concisely based ONLY on visible evidence. If a detail is not visible or unclear, say so explicitly. "
            f'User question: "{clean_custom}"'
        )
    elif safe_mode == "medicine":
        prompt = (
            "You are VisionAid AI assisting a blind user with medicine packaging. "
            "State the exact visible brand/generic name, dosage strength, formulation, instructions, and expiry date. "
            "If any text is blurry or cut off, explicitly warn that it cannot be confirmed. Never guess."
        )
    elif safe_mode in ("document", "ocr"):
        prompt = (
            "You are VisionAid AI. Transcribe all readable text accurately and verbatim, preserving numbers and dates. "
            "Explicitly state if any section is blurry or unreadable."
        )
    elif safe_mode == "navigation":
        prompt = (
            "You are VisionAid AI helping a blind user understand their immediate walking path. "
            "Describe visible obstacles, positions (left, center, right), and potential hazards in 2 to 3 concise sentences. "
            "Do not claim exact meter distances or guarantee a clear path."
        )
    else:
        prompt = (
            "You are VisionAid AI helping a blind person understand their surroundings. "
            "Describe the scene in 2 to 3 clear spoken sentences, naming prominent objects and positions (left, center, right). "
            "Distinguish visually similar items carefully (e.g. physical remote buttons vs phone touchscreen)."
        )

    if isinstance(history, list) and history:
        turns = []
        for item in history[-4:]:
            if isinstance(item, dict) and isinstance(item.get("text"), str) and item["text"].strip():
                role = "Assistant" if item.get("role") == "assistant" else "User"
                clean = re.sub(r"<[^>]*>", "", item["text"]).strip()[:180]
                turns.append(f"{role}: {clean}")
        if turns:
            prompt += "\n\nRecent context (describe ONLY what is visible in the current image):\n" + "\n".join(turns)

    lang = normalize_language(language)
    if lang == "te":
        prompt += "\n\nRespond naturally and completely in Telugu (తెలుగు) using 2 to 3 concise spoken sentences."
    elif lang == "hi":
        prompt += "\n\nRespond naturally and completely in Hindi (हिन्दी) using 2 to 3 concise spoken sentences."
    return prompt
