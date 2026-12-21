import { useEffect, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { CameraSession } from '../../core/CameraSession';
import { apiClient, type VisionResult } from '../../core/api-client';
import { speak, t } from '../../core/speech-i18n';
import { useApp } from '../../AppContext';

export default function VisionPage() {
  const { lang } = useApp();
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const [mode, setMode] = useState<'scene' | 'medicine' | 'document' | 'navigation'>('scene');
  const [prompt, setPrompt] = useState('');
  const [busy, setBusy] = useState(false);
  const [result, setResult] = useState<VisionResult | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    const cam = CameraSession.getInstance();
    let mounted = true;
    void cam.acquire().then((stream) => {
      if (mounted && videoRef.current) {
        videoRef.current.srcObject = stream;
        void videoRef.current.play().catch(() => {});
      }
    }).catch((err: Error) => {
      if (mounted) setError(err.message);
    });
    return () => {
      mounted = false;
      cam.release();
    };
  }, []);

  async function handleAnalyze() {
    if (!videoRef.current || busy) return;
    setBusy(true);
    setError(null);
    setResult(null);
    try {
      const blob = await CameraSession.getInstance().captureJpegBlob(videoRef.current, 640, 0.72);
      const data = await apiClient.analyzeVision(blob, mode, lang, prompt);
      setResult(data);
      speak(data.description, lang, { priority: true });
    } catch (err) {
      const msg = err instanceof Error ? err.message : 'Vision reasoning service unavailable.';
      setError(msg);
      speak(msg, lang, { priority: true });
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className="feature-page">
      <div className="feature-header">
        <h2>VisionAid AI</h2>
        <Link to="/" className="btn">{t('backHub', lang)}</Link>
      </div>

      <div className="stage">
        <video ref={videoRef} autoPlay playsInline muted />
      </div>

      <div className="row">
        {(['scene', 'medicine', 'document', 'navigation'] as const).map((m) => (
          <button key={m} type="button" className={`btn ${mode === m ? 'btn-primary' : ''}`} onClick={() => setMode(m)}>
            {m.charAt(0).toUpperCase() + m.slice(1)}
          </button>
        ))}
      </div>

      <div className="row">
        <input className="input" style={{ flex: 1, minWidth: 220 }} value={prompt} onChange={(e) => setPrompt(e.target.value)} placeholder="Optional question about the current view..." />
        <button className="btn btn-primary" type="button" disabled={busy} onClick={() => void handleAnalyze()}>
          {busy ? 'Analyzing...' : 'Scan Frame (640px)'}
        </button>
      </div>

      {result && (
        <div className="status-box" role="status">
          <div style={{ marginBottom: 6 }}>{result.description}</div>
          <div className="muted">{result.provider} · {result.model} · {result.latencyMs} ms</div>
        </div>
      )}
      {error && <div className="error-box" role="alert">{error} (No fabricated fallback returned.)</div>}
    </section>
  );
}
