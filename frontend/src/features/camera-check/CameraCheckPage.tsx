import { useEffect, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { CameraSession } from '../../core/CameraSession';
import { apiClient, type CameraQualityPayload } from '../../core/api-client';
import { speak, t } from '../../core/speech-i18n';
import { useApp } from '../../AppContext';

export default function CameraCheckPage() {
  const { lang } = useApp();
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const [quality, setQuality] = useState<CameraQualityPayload | null>(null);
  const [wsState, setWsState] = useState<'connecting' | 'connected' | 'offline'>('connecting');
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    const cam = CameraSession.getInstance();
    let ws: WebSocket | null = null;
    let sendTimer: number | null = null;
    let closed = false;

    async function connect() {
      try {
        const stream = await cam.acquire();
        if (closed || !videoRef.current) return;
        videoRef.current.srcObject = stream;
        await videoRef.current.play().catch(() => {});

        const { ticket } = await apiClient.issueWsTicket('camera_quality');
        if (closed) return;

        ws = new WebSocket(apiClient.buildCvWebSocketUrl(ticket));
        ws.onopen = () => {
          setWsState('connected');
          sendTimer = window.setInterval(() => {
            if (!ws || ws.readyState !== WebSocket.OPEN || !videoRef.current || ws.bufferedAmount > 0) return;
            void cam.captureJpegBlob(videoRef.current, 320, 0.7).then((blob) => blob.arrayBuffer()).then((buf) => {
              ws?.send(buf);
            }).catch(() => {});
          }, 500);
        };
        ws.onmessage = (ev) => {
          try {
            const msg = JSON.parse(String(ev.data)) as { stateChanged?: boolean; payload?: CameraQualityPayload };
            if (msg.payload) {
              setQuality(msg.payload);
              if (msg.stateChanged) speak(msg.payload.message, lang);
            }
          } catch { /* ignore malformed frame */ }
        };
        ws.onerror = () => setWsState('offline');
        ws.onclose = () => {
          if (!closed) setWsState('offline');
        };
      } catch (err) {
        if (!closed) {
          setWsState('offline');
          setError(err instanceof Error ? err.message : 'Unable to connect to CV WebSocket.');
        }
      }
    }

    void connect();

    return () => {
      closed = true;
      if (sendTimer !== null) window.clearInterval(sendTimer);
      ws?.close();
      cam.release();
    };
  }, [lang]);

  return (
    <section className="feature-page">
      <div className="feature-header">
        <h2>Optima Vision (Camera Check)</h2>
        <Link to="/" className="btn">{t('backHub', lang)}</Link>
      </div>

      <div className="row">
        <span className={`pill ${wsState === 'connected' ? 'pill-ok' : 'pill-warn'}`}>WS: {wsState}</span>
        {quality && (
          <>
            <span className={`pill ${quality.state === 'clear' ? 'pill-ok' : 'pill-err'}`}>State: {quality.state.toUpperCase()}</span>
            <span className="pill">Score: {quality.qualityScore}%</span>
            <span className="pill">Blur: {quality.blurScoreLaplacian}</span>
            <span className="pill">Glare: {Math.round(quality.glareRatio * 100)}%</span>
            <span className="pill">{quality.latencyMs} ms</span>
          </>
        )}
      </div>

      <div className="stage">
        <video ref={videoRef} autoPlay playsInline muted />
        <div className="stage-overlay">{quality ? quality.message : 'Waiting for binary WebSocket optical analysis...'}</div>
      </div>

      {error && <div className="error-box">{error}</div>}
    </section>
  );
}
