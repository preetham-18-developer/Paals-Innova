/**
 * Unified en / te / hi localization, speech synthesis (TTS), and language store.
 * Zero setInterval polling — notifies subscribers synchronously.
 */
import type { LangCode } from './staircase-decision';

const LANG_KEY = 'smartnav_lang';

const BCP47: Record<LangCode, string> = {
  en: 'en-IN',
  te: 'te-IN',
  hi: 'hi-IN',
};

const OBJECT_LABELS: Record<string, { te: string; hi: string }> = {
  person: { te: 'వ్యక్తి', hi: 'व्यक्ति' },
  chair: { te: 'కుర్చీ', hi: 'कुर्सी' },
  couch: { te: 'సోఫా', hi: 'सोफ़ा' },
  table: { te: 'టేబుల్', hi: 'मेज़' },
  'dining table': { te: 'టేబుల్', hi: 'मेज़' },
  bottle: { te: 'బాటిల్', hi: 'बोतल' },
  cup: { te: 'కప్పు', hi: 'कप' },
  car: { te: 'కారు', hi: 'कार' },
  bicycle: { te: 'సైకిల్', hi: 'साइकिल' },
  motorcycle: { te: 'బైక్', hi: 'मोटरसाइकिल' },
  dog: { te: 'కుక్క', hi: 'कुत्ता' },
  cat: { te: 'పిల్లి', hi: 'बिल्ली' },
  backpack: { te: 'బ్యాగ్', hi: 'बैग' },
  laptop: { te: 'ల్యాప్‌టాప్', hi: 'लैपटॉप' },
  'cell phone': { te: 'ఫోన్', hi: 'फ़ोन' },
};

const COPY: Record<LangCode, Record<string, string>> = {
  en: {
    hubTitle: 'SmartNav v2',
    hubSub: 'Minimal, fast, voice-first vision companion.',
    tapSpeak: 'Tap to Speak',
    listening: 'Listening...',
    emergencySos: 'Emergency SOS',
    profile: 'Profile',
    backHub: 'Back to Hub',
    openPath: 'Path clear — move cautiously.',
    stopAhead: 'Stop. Obstacle directly ahead.',
    tooClose: 'Too close. Step back slightly.',
    optimalDist: 'Correct distance. Hold position.',
    tooFar: 'Gap ahead. Move forward slightly.',
  },
  te: {
    hubTitle: 'స్మార్ట్‌నావ్ v2',
    hubSub: 'సరళమైన, వేగవంతమైన వాయిస్ విజన్ సహాయకుడు.',
    tapSpeak: 'మాట్లాడటానికి నొక్కండి',
    listening: 'వింటున్నాను...',
    emergencySos: 'ఎమర్జెన్సీ SOS',
    profile: 'ప్రొఫైల్',
    backHub: 'హబ్‌కు తిరిగి',
    openPath: 'దారి ఖాళీగా ఉంది — జాగ్రత్తగా నడవండి.',
    stopAhead: 'ఆగండి. ముందు అడ్డంకి ఉంది.',
    tooClose: 'చాలా దగ్గరగా ఉన్నారు. కొంచెం వెనక్కి వెళ్ళండి.',
    optimalDist: 'సరైన దూరం. ఇక్కడే ఆగండి.',
    tooFar: 'ముందు ఖాళీ ఉంది. కొంచెం ముందుకు వెళ్ళండి.',
  },
  hi: {
    hubTitle: 'स्मार्टनाव v2',
    hubSub: 'सरल, तेज़ वॉइस-फर्स्ट विज़न साथी।',
    tapSpeak: 'बोलने के लिए टैप करें',
    listening: 'सुन रहा हूँ...',
    emergencySos: 'इमरजेंसी SOS',
    profile: 'प्रोफ़ाइल',
    backHub: 'हब पर वापस',
    openPath: 'रास्ता साफ़ है — सावधानी से चलें।',
    stopAhead: 'रुकें। सामने रुकावट है।',
    tooClose: 'बहुत करीब हैं। थोड़ा पीछे हटें।',
    optimalDist: 'सही दूरी। यहीं रुकें।',
    tooFar: 'आगे जगह है। थोड़ा आगे बढ़ें।',
  },
};

export function getSavedLanguage(): LangCode {
  try {
    const val = localStorage.getItem(LANG_KEY);
    return val === 'te' || val === 'hi' ? val : 'en';
  } catch {
    return 'en';
  }
}

export function saveLanguage(lang: LangCode): void {
  try {
    localStorage.setItem(LANG_KEY, lang);
  } catch { /* noop */ }
}

export function t(key: string, lang: LangCode): string {
  return COPY[lang]?.[key] ?? COPY.en[key] ?? key;
}

export function translateObjectLabel(label: string, lang: LangCode): string {
  if (lang === 'en') return label;
  const entry = OBJECT_LABELS[label.toLowerCase()];
  return entry ? entry[lang] : label;
}

export function speak(text: string, lang: LangCode, opts?: { priority?: boolean; rate?: number }): void {
  if (typeof window === 'undefined' || !window.speechSynthesis || !text.trim()) return;
  const synth = window.speechSynthesis;
  const clean = text.replace(/[*#_~`]/g, '').trim();
  if (!clean) return;

  if (opts?.priority && (synth.speaking || synth.pending)) {
    synth.cancel();
  } else if (synth.speaking && !opts?.priority) {
    return;
  }

  const utterance = new SpeechSynthesisUtterance(clean);
  utterance.lang = BCP47[lang] ?? 'en-IN';
  utterance.rate = opts?.rate ?? 1.0;

  const voices = synth.getVoices();
  const match = voices.find((v) => v.lang.toLowerCase().startsWith(lang));
  if (match) utterance.voice = match;

  if (synth.paused) synth.resume();
  synth.speak(utterance);
}

export function getDeviceId(): string {
  const key = 'smartnav_device_id';
  try {
    const existing = localStorage.getItem(key);
    if (existing) return existing;
    const generated = `dev_${crypto.randomUUID()}`;
    localStorage.setItem(key, generated);
    return generated;
  } catch {
    return 'dev_browser';
  }
}
