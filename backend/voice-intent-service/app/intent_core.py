"""Core constants, validation, and sanitization for voice-intent-service."""

from __future__ import annotations

import hashlib
import json
import re
from typing import Any

GEMINI_PRIMARY_MODEL = "gemini-3.5-flash-lite"
GEMINI_FALLBACK_MODEL = "gemini-3.5-flash"
NVIDIA_FALLBACK_MODEL = "nvidia/nemotron-3.5-super-vl-120b-a12b"

GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
NVIDIA_ENDPOINT = "https://integrate.api.nvidia.com/v1/chat/completions"

ALLOWED_INTENTS = frozenset({
    "visual_question",
    "describe_scene",
    "count_objects",
    "read_text",
    "navigation",
    "object_detection",
    "queue_analysis",
    "camera_check",
    "night_vision",
    "staircase_detection",
    "general_question",
    "language_switch",
    "open_profile",
    "clarification",
    "cancel",
    "sos_confirmation",
})

ALLOWED_MODULES = frozenset({
    "none",
    "pathguide",
    "object_detection",
    "vision_aid",
    "queue_detector",
    "optima_vision",
    "night_vision",
    "staircase",
})

ALLOWED_VISION_MODES = frozenset({"scene", "medicine", "document", "navigation"})
ALLOWED_LANGUAGES = frozenset({"en", "te", "hi"})

ALLOWED_AUDIO_MIMES = frozenset({
    "audio/webm",
    "audio/ogg",
    "audio/mp4",
    "audio/mpeg",
    "audio/mp3",
    "audio/wav",
    "audio/x-wav",
    "audio/aac",
    "audio/x-m4a",
})

MAX_AUDIO_BYTES = 3 * 1024 * 1024
MAX_TRANSCRIPT_LEN = 500

INTENT_TO_MODULE = {
    "navigation": "pathguide",
    "object_detection": "object_detection",
    "queue_analysis": "queue_detector",
    "camera_check": "optima_vision",
    "night_vision": "night_vision",
    "staircase_detection": "staircase",
}

INLINE_VISUAL_INTENTS = frozenset({
    "visual_question",
    "describe_scene",
    "count_objects",
    "read_text",
})

DEFAULT_PROMPTS = {
    "en": {
        "clarify": "Could you please repeat that? Ask about what is ahead, reading text, stairs, or navigation.",
        "help": "I am Argus, your SmartNav assistant. Ask naturally in English, Telugu, or Hindi.",
    },
    "te": {
        "clarify": "దయచేసి మళ్లీ చెప్పండి. మీ ముందు ఏముందో, మెట్లు, లేదా దారి చూపమని అడగవచ్చు.",
        "help": "నేను ఆర్గస్. తెలుగు, హిందీ లేదా ఇంగ్లీష్‌లో సహజంగా అడగవచ్చు.",
    },
    "hi": {
        "clarify": "कृपया दोबारा बोलें। आप सामने की चीज़ों, सीढ़ियों, या रास्ते के बारे में पूछ सकते हैं।",
        "help": "मैं आर्गस हूँ। आप हिंदी, तेलुगु या अंग्रेज़ी में स्वाभाविक रूप से पूछ सकते हैं।",
    },
}

SYSTEM_INSTRUCTION = """You are the conversational AI brain for SmartNav (Argus.AI), a multilingual accessibility companion for blind and visually impaired users.
Understand English ("en"), Telugu ("te"), Hindi ("hi"), or mixed speech (Tenglish/Hinglish).
If audio is provided, transcribe spoken words into "transcript" and detect language. If silent or unintelligible, return transcript="", intent="clarification", confidence=0.1.
Allowed intents: visual_question, describe_scene, count_objects, read_text, navigation, object_detection, queue_analysis, camera_check, night_vision, staircase_detection, general_question, language_switch, open_profile, clarification, cancel, sos_confirmation.
Use "staircase_detection" when the user asks about stairs, steps, upstairs, or downstairs ahead.
Use "sos_confirmation" ONLY for explicit emergency distress calls (never for "help me walk").
Write "response" strictly in the pure native script of "responseLanguage" (no markdown).
For visual intents, populate visionMode (scene|medicine|document|navigation) and a self-contained visionPrompt, and keep response to a brief acknowledgment.
Respond strictly as valid JSON:
{"intent":"...","transcript":"...","detectedLanguage":"en|te|hi","responseLanguage":"en|te|hi","targetModule":"none|pathguide|object_detection|vision_aid|queue_detector|optima_vision|night_vision|staircase","visionMode":"scene|medicine|document|navigation","visionPrompt":"...","confidence":0.9,"response":"..."}"""


def normalize_language(raw: str | None) -> str:
    val = (raw or "en").lower().strip()
    if val.startswith("te") or "telugu" in val or "తెలుగు" in val:
        return "te"
    if val.startswith("hi") or "hindi" in val or "हिन्दी" in val or "हिंदी" in val:
        return "hi"
    return "en"


def sanitize_text(text: Any, max_len: int = 480) -> str:
    cleaned = re.sub(r"<[^>]*>", "", str(text or ""))
    cleaned = re.sub(r"[*#_~`]", "", cleaned)
    cleaned = re.sub(r"\s+", " ", cleaned).strip()
    return cleaned[:max_len]


def sanitize_history(history: Any) -> list[dict[str, str]]:
    if not isinstance(history, list):
        return []
    out: list[dict[str, str]] = []
    for item in history[-4:]:
        if not isinstance(item, dict):
            continue
        txt = sanitize_text(item.get("text", ""), 200)
        if txt:
            out.append({
                "role": "assistant" if item.get("role") == "assistant" else "user",
                "text": txt,
            })
    return out


def extract_json_object(raw_text: str) -> dict[str, Any] | None:
    trimmed = (raw_text or "").strip()
    if not trimmed:
        return None
    for candidate in (trimmed,):
        try:
            obj = json.loads(candidate)
            if isinstance(obj, dict):
                return obj
        except Exception:
            pass
    fenced = re.search(r"```(?:json)?\s*([\s\S]*?)```", trimmed, re.IGNORECASE)
    if fenced:
        try:
            obj = json.loads(fenced.group(1).strip())
            if isinstance(obj, dict):
                return obj
        except Exception:
            pass
    start, end = trimmed.find("{"), trimmed.rfind("}")
    if start != -1 and end > start:
        try:
            obj = json.loads(trimmed[start : end + 1])
            if isinstance(obj, dict):
                return obj
        except Exception:
            pass
    return None


def validate_intent_payload(
    raw: dict[str, Any] | None,
    requested_lang: str = "en",
    fallback_transcript: str = "",
    is_audio_input: bool = False,
) -> dict[str, Any]:
    safe_req = normalize_language(requested_lang)
    if not isinstance(raw, dict):
        return {
            "intent": "clarification",
            "targetModule": "none",
            "visionMode": "scene",
            "visionPrompt": "",
            "transcript": sanitize_text(fallback_transcript, MAX_TRANSCRIPT_LEN),
            "detectedLanguage": safe_req,
            "responseLanguage": safe_req,
            "confidence": 0.0,
            "response": DEFAULT_PROMPTS[safe_req]["clarify"],
        }

    intent = raw.get("intent") if raw.get("intent") in ALLOWED_INTENTS else "clarification"
    try:
        confidence = float(raw.get("confidence", 0.0))
    except (TypeError, ValueError):
        confidence = 0.0
    confidence = max(0.0, min(1.0, confidence))

    # Never trigger SOS on low confidence
    if intent == "sos_confirmation" and confidence < 0.75:
        intent = "clarification"

    detected_lang = normalize_language(raw.get("detectedLanguage") or safe_req)
    response_lang = normalize_language(raw.get("responseLanguage") or raw.get("language") or detected_lang)
    transcript = sanitize_text(raw.get("transcript") or fallback_transcript, MAX_TRANSCRIPT_LEN)

    if is_audio_input and not transcript:
        intent = "clarification"

    if intent in INTENT_TO_MODULE:
        target_module = INTENT_TO_MODULE[intent]
    elif intent in INLINE_VISUAL_INTENTS:
        raw_mod = raw.get("targetModule")
        target_module = raw_mod if raw_mod in ALLOWED_MODULES and raw_mod == "vision_aid" else "none"
    else:
        target_module = "none"

    raw_mode = raw.get("visionMode")
    if raw_mode in ALLOWED_VISION_MODES:
        vision_mode = raw_mode
    elif intent == "read_text":
        vision_mode = "document"
    else:
        vision_mode = "scene"

    vision_prompt = "" if intent == "clarification" else sanitize_text(raw.get("visionPrompt") or transcript, 300)
    response = sanitize_text(raw.get("response"), 480)
    if not response or (intent == "clarification" and is_audio_input and not transcript):
        key = "help" if intent == "general_question" else "clarify"
        response = DEFAULT_PROMPTS[response_lang][key]

    return {
        "intent": intent,
        "targetModule": target_module,
        "visionMode": vision_mode,
        "visionPrompt": vision_prompt,
        "transcript": transcript,
        "detectedLanguage": detected_lang,
        "responseLanguage": response_lang,
        "confidence": confidence,
        "response": response,
    }


def build_text_cache_key(lang: str, transcript: str, history: list[dict[str, str]]) -> str:
    norm_text = re.sub(r"\s+", " ", transcript.lower().strip())
    history_digest = json.dumps(history, sort_keys=True, ensure_ascii=False)
    digest = hashlib.sha256(f"{norm_text}|{history_digest}".encode("utf-8")).hexdigest()
    return f"smartnav:v2:intent:cache:{normalize_language(lang)}:{digest}"


def is_cacheable_intent(intent_data: dict[str, Any]) -> bool:
    """Strictly exclude SOS, clarifications, errors, and low-confidence intents from Redis cache."""
    intent = intent_data.get("intent")
    confidence = float(intent_data.get("confidence", 0.0))
    return intent not in ("sos_confirmation", "clarification", "cancel") and confidence >= 0.70
