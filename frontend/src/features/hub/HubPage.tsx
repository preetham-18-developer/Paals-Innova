import React, { useEffect, useState } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import { apiClient } from '../../core/api-client';
import { speak, t } from '../../core/speech-i18n';
import { useApp } from '../../AppContext';

const MODULES = [
  { to: '/navigate', tag: 'Edge CV', title: 'PathGuide & Night Vision', sub: 'Adaptive obstacle guidance with low-light enhancement.' },
  { to: '/objects', tag: 'Web Worker', title: 'Object Detection Pro', sub: 'Off-thread COCO-SSD tracking with on-demand scene inspect.' },
  { to: '/vision', tag: 'Cloud AI', title: 'VisionAid AI', sub: 'Scene, medicine, and document explanation (640px JPEG).' },
  { to: '/queue', tag: 'Tracking', title: 'Queue Detection', sub: 'Multi-person corridor tracking and distance guidance.' },
  { to: '/camera-check', tag: 'WebSocket', title: 'Optima Vision', sub: 'Live binary JPEG clarity, glare, and blur check.' },
  { to: '/staircase', tag: 'ONNX', title: 'Staircase Detection', sub: 'Multi-frame confirmation with honest model status.' },
  { to: '/navigate?mode=ON', tag: 'Low Light', title: 'Night Vision Mode', sub: 'Force software gamma boost in dim environments.' },
];

const MODULE_TO_ROUTE: Record<string, string> = {
  pathguide: '/navigate',
  night_vision: '/navigate?mode=ON',
  object_detection: '/objects',
  vision_aid: '/vision',
  queue_detector: '/queue',
  optima_vision: '/camera-check',
  staircase: '/staircase',
};

export default function HubPage() {
  const { lang, openSosModal, openProfileModal } = useApp();
  const navigate = useNavigate();
  const [command, setCommand] = useState('');
  const [reply, setReply] = useState<string | null>(null);
  const [healthLabel, setHealthLabel] = useState('Checking backend...');
  const [healthOk, setHealthOk] = useState<boolean | null>(null);

  useEffect(() => {
    let cancelled = false;
    void apiClient.getHealth()
      .then((h) => {
        if (cancelled) return;
        const ok = h.core === 'UP';
        setHealthOk(ok);
        setHealthLabel(`Core ${h.core} · PG ${h.postgres} · Redis ${h.redis}`);
      })
      .catch(() => {
        if (cancelled) return;
        setHealthOk(false);
        setHealthLabel('Core API offline (client CV modules still work)');
      });
    return () => { cancelled = true; };
  }, []);

  async function handleCommandSubmit(e: React.FormEvent) {
    e.preventDefault();
    const text = command.trim();
    if (!text) return;
    setReply(null);
    try {
      const intent = await apiClient.classifyTextIntent(text, lang);
      setReply(`${intent.response} (${intent.intent}, ${intent.latencyMs} ms${intent.cacheHit ? ', cache hit' : ''})`);
      speak(intent.response, intent.responseLanguage || lang, { priority: true });
      if (intent.intent === 'sos_confirmation') {
        openSosModal();
      } else if (intent.intent === 'open_profile') {
        openProfileModal();
      } else if (MODULE_TO_ROUTE[intent.targetModule]) {
        navigate(MODULE_TO_ROUTE[intent.targetModule]);
      }
    } catch (err) {
      const fallbackMsg = err instanceof Error ? err.message : 'Voice AI unavailable.';
      setReply(fallbackMsg);
    }
  }

  return (
    <section>
      <div className="hub-hero">
        <div>
          <h1>{t('hubTitle', lang)}</h1>
          <p>{t('hubSub', lang)}</p>
        </div>
        <span className={`pill ${healthOk === true ? 'pill-ok' : healthOk === false ? 'pill-warn' : ''}`}>
          {healthLabel}
        </span>
      </div>

      <form className="panel row" onSubmit={handleCommandSubmit} style={{ marginBottom: 20 }}>
        <input
          className="input"
          style={{ flex: 1, minWidth: 220 }}
          value={command}
          onChange={(e) => setCommand(e.target.value)}
          placeholder='Ask Argus (e.g. "Are there stairs ahead?" or "Open queue detector")'
          aria-label="Voice or text command"
        />
        <button className="btn btn-primary" type="submit">{t('tapSpeak', lang)}</button>
      </form>
      {reply && <div className="status-box" style={{ marginBottom: 16 }} role="status">{reply}</div>}

      <div className="grid">
        {MODULES.map((m) => (
          <Link key={m.title} to={m.to} className="card">
            <span className="card-tag">{m.tag}</span>
            <span className="card-title">{m.title}</span>
            <span className="card-sub">{m.sub}</span>
          </Link>
        ))}
      </div>
    </section>
  );
}
