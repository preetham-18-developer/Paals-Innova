/**
 * Single API client targeting core-platform-service (VITE_API_BASE_URL, default http://localhost:8080).
 * ZERO hardcoded n8n webhook URLs, Twilio credentials, or AI API keys.
 */
import { getDeviceId } from './speech-i18n';
import type { LangCode, StairClassifyPayload } from './staircase-decision';

const API_BASE = (import.meta.env.VITE_API_BASE_URL as string | undefined)?.replace(/\/$/, '') || 'http://localhost:8080';

export interface ApiEnvelope<T> {
  success: boolean;
  data?: T;
  error?: { code: string; message: string; service?: string; retryable?: boolean; retryAfterSeconds?: number };
}

export interface ContactRecord {
  contactId: string;
  contactName: string;
  phoneE164: string;
  relationship: string;
  priorityOrder: 1 | 2;
  isTestContact: boolean;
}

export interface ProfileRecord {
  profileId: string;
  deviceId: string;
  displayName: string;
  phoneNumber: string | null;
  preferredLanguage: LangCode;
  autoDetectLanguage: boolean;
  wakeWordEnabled: boolean;
  speechRate: number;
  highContrast: boolean;
  onboardingCompleted: boolean;
  contacts: ContactRecord[];
}

export interface SosAck {
  eventId: string;
  status: string;
  testMode: boolean;
  duplicateSuppressed: boolean;
  hasLocation: boolean;
  mapsUrl: string | null;
  emergencyHelpline: string;
}

export interface VisionResult {
  description: string;
  mode: string;
  language: string;
  provider: string;
  model: string;
  latencyMs: number;
}

export interface IntentResult {
  intent: string;
  targetModule: string;
  visionMode: string;
  visionPrompt: string;
  transcript: string;
  detectedLanguage: LangCode;
  responseLanguage: LangCode;
  confidence: number;
  response: string;
  cacheHit: boolean;
  latencyMs: number;
}

export interface CameraQualityPayload {
  state: 'clear' | 'blurry' | 'obstructed' | 'black' | 'low_light';
  qualityScore: number;
  brightness: number;
  blurScoreLaplacian: number;
  darkCellRatio: number;
  glareRatio: number;
  lockModules: boolean;
  message: string;
  latencyMs: number;
}

function baseHeaders(extra?: Record<string, string>): Record<string, string> {
  return {
    'X-Device-Id': getDeviceId(),
    ...extra,
  };
}

async function requestJson<T>(path: string, init: RequestInit = {}): Promise<T> {
  const resp = await fetch(`${API_BASE}${path}`, {
    ...init,
    headers: {
      ...baseHeaders(),
      ...(init.headers as Record<string, string> | undefined),
    },
  });
  const body = (await resp.json().catch(() => null)) as ApiEnvelope<T> | null;
  if (!resp.ok || !body?.success || body.data === undefined) {
    throw new Error(body?.error?.message ?? `Request failed (HTTP ${resp.status}).`);
  }
  return body.data;
}

export const apiClient = {
  baseUrl: API_BASE,

  getHealth(): Promise<{ core: string; postgres: string; redis: string; services: Record<string, { status: string; circuitState: string; latencyMs: number | null }> }> {
    return requestJson('/api/health');
  },

  getProfile(): Promise<ProfileRecord> {
    return requestJson('/api/v2/profile');
  },

  saveProfile(payload: {
    displayName: string;
    phoneNumber?: string;
    preferredLanguage: LangCode;
    autoDetectLanguage: boolean;
    wakeWordEnabled: boolean;
    speechRate: number;
    highContrast: boolean;
    onboardingCompleted: boolean;
  }): Promise<ProfileRecord> {
    return requestJson('/api/v2/profile', {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    });
  },

  listContacts(): Promise<ContactRecord[]> {
    return requestJson('/api/v2/contacts');
  },

  addContact(payload: {
    contactName: string;
    phoneE164: string;
    relationship?: string;
    priorityOrder: 1 | 2;
    isTestContact: boolean;
  }): Promise<ContactRecord> {
    return requestJson('/api/v2/contacts', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    });
  },

  triggerSos(payload: {
    eventId: string;
    triggerMethod: 'manual' | 'voice' | 'shake' | 'safe_test';
    language: LangCode;
    testMode: boolean;
    contactName?: string;
    phoneNumber?: string;
    location?: { latitude: number; longitude: number; accuracyMeters?: number; capturedAt?: string } | null;
  }): Promise<SosAck> {
    return requestJson('/api/v2/sos', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'Idempotency-Key': payload.eventId,
      },
      body: JSON.stringify(payload),
    });
  },

  classifyTextIntent(transcript: string, language: LangCode): Promise<IntentResult> {
    return requestJson('/api/v2/voice/intent/text', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ transcript, language, autoDetectLanguage: true }),
    });
  },

  async analyzeVision(blob: Blob, mode: string, language: LangCode, customPrompt = ''): Promise<VisionResult> {
    const form = new FormData();
    form.append('image', blob, 'frame.jpg');
    form.append('mode', mode);
    form.append('language', language);
    if (customPrompt.trim()) form.append('customPrompt', customPrompt.trim());

    const resp = await fetch(`${API_BASE}/api/v2/vision/analyze`, {
      method: 'POST',
      headers: baseHeaders(),
      body: form,
    });
    const body = (await resp.json().catch(() => null)) as ApiEnvelope<VisionResult> | null;
    if (!resp.ok || !body?.success || !body.data) {
      throw new Error(body?.error?.message ?? `Vision AI unavailable (HTTP ${resp.status}).`);
    }
    return body.data;
  },

  async classifyStaircase(blob: Blob, language: LangCode): Promise<StairClassifyPayload> {
    const form = new FormData();
    form.append('frame', blob, 'stair.jpg');
    form.append('language', language);

    const resp = await fetch(`${API_BASE}/api/v2/cv/staircase/classify`, {
      method: 'POST',
      headers: baseHeaders(),
      body: form,
    });
    const body = (await resp.json().catch(() => null)) as ApiEnvelope<StairClassifyPayload> | null;
    if (body?.data) {
      return body.data;
    }
    throw new Error(body?.error?.message ?? `Staircase classifier unavailable (HTTP ${resp.status}).`);
  },

  issueWsTicket(scope: 'camera_quality' | 'staircase'): Promise<{ ticket: string; scope: string; expiresInSeconds: number }> {
    return requestJson('/api/v2/cv/ws-ticket', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ scope }),
    });
  },

  buildCvWebSocketUrl(ticket: string): string {
    const wsBase = API_BASE.replace(/^http/i, 'ws');
    return `${wsBase}/ws/v2/cv/camera-quality?ticket=${encodeURIComponent(ticket)}`;
  },
};
