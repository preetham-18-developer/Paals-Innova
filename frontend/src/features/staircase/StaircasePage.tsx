import { useEffect, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { CameraSession } from '../../core/CameraSession';
import { apiClient } from '../../core/api-client';
import { StaircaseDecision, type StairClassifyPayload, type StairState } from '../../core/staircase-decision';
import { speak, t } from '../../core/speech-i18n';
import { useApp } from '../../AppContext';

export default function StaircasePage() {
  const { lang } = useApp();
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const fsmRef = useRef(new StaircaseDecision());
  const [active, setActive] = useState(false);
  const [fsmState, setFsmState] = useState<StairState>('NONE');
  const [lastResult, setLastResult] = useState<StairClassifyPayload | null>(null);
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

  useEffect(() => {
    if (!active) return;
    let cancelled = false;
    let timer: number | undefined;

    const loop = async () => {
      if (cancelled || !videoRef.current) return;
      try {
        const blob = await CameraSession.getInstance().captureJpegBlob(videoRef.current, 320, 0.72);
        const res = await apiClient.classifyStaircase(blob, lang);
        if (cancelled) return;
        setLastResult(res);
        setError(null);
        const dec = fsmRef.current.update(res, lang);
        setFsmState(dec.state);
        if (dec.announcement) speak(dec.announcement, lang, { priority: true });
      } catch (err) {
        if (cancelled) return;
        setError(err instanceof Error ? err.message : 'Staircase service unavailable.');
        const dec = fsmRef.current.update(null, lang);
        setFsmState(dec.state);
      } finally {
        if (!cancelled) timer = window.setTimeout(() => void loop(), 700);
      }
    };

    void loop();
    return () => {
      cancelled = true;
      if (timer !== undefined) window.clearTimeout(timer);
    };
  }, [active, lang]);

  return (
    <section className="feature-page">
      <div className="feature-header">
        <h2>Staircase Detection</h2>
        <Link to="/" className="btn">{t('backHub', lang)}</Link>
      </div>

      <div className="row">
        <button className={`btn ${active ? 'btn-danger' : 'btn-primary'}`} type="button" onClick={() => setActive((a) => !a)}>
          {active ? 'Stop Detection' : 'Start Detection'}
        </button>
        <span className={`pill ${fsmState === 'CONFIRMED' ? 'pill-err' : 'pill-warn'}`}>FSM: {fsmState}</span>
        {lastResult && (
          <span className={`pill ${lastResult.status === 'unavailable' ? 'pill-warn' : 'pill-ok'}`}>
            Source: {lastResult.source}
          </span>
        )}
        {lastResult?.confidence !== null && lastResult?.confidence !== undefined && (
          <span className="pill">Conf: {Math.round(lastResult.confidence * 100)}%</span>
        )}
      </div>

      <div className="stage">
        <video ref={videoRef} autoPlay playsInline muted />
        <div className="stage-overlay">
          {lastResult ? lastResult.observation : 'Press Start Detection to classify stairs with local ONNX Runtime.'}
        </div>
      </div>

      {lastResult?.status === 'unavailable' && (
        <div className="status-box">
          ONNX model file is not yet mounted in <code>cv-hazard-service</code> (<code>/models/staircase.onnx</code>). Returning honest unavailable status — never fabricating stair alerts.
        </div>
      )}
      {error && <div className="error-box">{error}</div>}
    </section>
  );
}
