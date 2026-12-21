/**
 * Multi-frame confirmation FSM ported from SmartNav v1 staircase-detection/decision.js.
 */
export type LangCode = 'en' | 'te' | 'hi';
export type StairState = 'NONE' | 'HYPOTHESIS' | 'CONFIRMED' | 'UNCERTAIN';

export interface StairClassifyPayload {
  stairsDetected: boolean;
  direction: 'upstairs' | 'downstairs' | 'unknown' | null;
  position: 'ahead' | 'left' | 'right' | 'unknown' | null;
  confidence: number | null;
  status: 'observed' | 'not_detected' | 'uncertain' | 'unavailable';
  source: string;
  observation: string;
  latencyMs: number;
}

const PHRASES: Record<LangCode, Record<string, string>> = {
  en: {
    unavailable: 'Staircase detection is unavailable. Do not rely on it.',
    uncertain: 'Stair direction is uncertain. Stop and check carefully.',
    none: 'No stairs detected in this view.',
    upstairs: 'Stairs may be going up ahead. Stop and check.',
    downstairs: 'Stairs may be going down ahead. Stop and check.',
  },
  te: {
    unavailable: 'మెట్ల గుర్తింపు అందుబాటులో లేదు. దీనిపై ఆధారపడవద్దు.',
    uncertain: 'మెట్ల దిశ స్పష్టంగా లేదు. ఆగి జాగ్రత్తగా తనిఖీ చేయండి.',
    none: 'ఈ దృశ్యంలో మెట్లు గుర్తించబడలేదు.',
    upstairs: 'ముందు పైకి వెళ్లే మెట్లు ఉండవచ్చు. ఆగి తనిఖీ చేయండి.',
    downstairs: 'ముందు కిందికి వెళ్లే మెట్లు ఉండవచ్చు. ఆగి తనిఖీ చేయండి.',
  },
  hi: {
    unavailable: 'सीढ़ी पहचान अभी उपलब्ध नहीं है। इस पर निर्भर न रहें।',
    uncertain: 'सीढ़ी की दिशा स्पष्ट नहीं है। रुककर सावधानी से जांचें।',
    none: 'इस दृश्य में कोई सीढ़ी नहीं मिली।',
    upstairs: 'आगे ऊपर जाने वाली सीढ़ियाँ हो सकती हैं। रुककर जांचें।',
    downstairs: 'आगे नीचे जाने वाली सीढ़ियाँ हो सकती हैं। रुककर जांचें।',
  },
};

export class StaircaseDecision {
  private history: Array<{ label: 'upstairs' | 'downstairs' | null; observed: boolean; status: string }> = [];
  private currentDirection: 'upstairs' | 'downstairs' | null = null;
  private lastKey = '';
  private lastAt = 0;

  constructor(
    private readonly windowSize = 5,
    private readonly confirmHits = 3,
    private readonly switchHits = 4,
    private readonly cooldownMs = 8000,
  ) {}

  reset(): void {
    this.history = [];
    this.currentDirection = null;
    this.lastKey = '';
    this.lastAt = 0;
  }

  update(result: StairClassifyPayload | null, lang: LangCode): { state: StairState; announcement: string | null } {
    const now = Date.now();
    const dict = PHRASES[lang] ?? PHRASES.en;

    if (!result || result.status === 'unavailable') {
      this.history = [...this.history, { label: null, observed: false, status: 'unavailable' }].slice(-this.windowSize);
      return { state: 'UNCERTAIN', announcement: this.emit('unavailable', dict.unavailable, now) };
    }

    const label = result.status === 'observed' && (result.direction === 'upstairs' || result.direction === 'downstairs')
      ? result.direction
      : null;
    this.history = [
      ...this.history,
      { label, observed: result.stairsDetected || result.status === 'uncertain', status: result.status },
    ].slice(-this.windowSize);

    const up = this.history.filter((h) => h.label === 'upstairs').length;
    const down = this.history.filter((h) => h.label === 'downstairs').length;
    const best: 'upstairs' | 'downstairs' = down > up ? 'downstairs' : 'upstairs';
    const hits = Math.max(up, down);
    const needed = this.currentDirection && best !== this.currentDirection ? this.switchHits : this.confirmHits;

    if (hits >= needed) {
      this.currentDirection = best;
      return { state: 'CONFIRMED', announcement: this.emit(`dir-${best}-${lang}`, dict[best], now) };
    }
    if (this.history.some((h) => h.observed)) {
      return { state: 'HYPOTHESIS', announcement: this.emit(`uncertain-${lang}`, dict.uncertain, now) };
    }
    const misses = this.history.filter((h) => h.status === 'not_detected').length;
    return misses >= this.confirmHits
      ? { state: 'NONE', announcement: this.emit(`none-${lang}`, dict.none, now) }
      : { state: 'UNCERTAIN', announcement: null };
  }

  private emit(key: string, msg: string, now: number): string | null {
    if (key !== this.lastKey || now - this.lastAt >= this.cooldownMs) {
      this.lastKey = key;
      this.lastAt = now;
      return msg;
    }
    return null;
  }
}
