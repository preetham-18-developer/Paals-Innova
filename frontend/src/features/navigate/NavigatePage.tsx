import { useEffect, useRef, useState } from 'react';
import { Link, useSearchParams } from 'react-router-dom';
import { CameraSession } from '../../core/CameraSession';
import { AdaptiveFrameEngine, type MotionTier } from '../../core/AdaptiveFrameEngine';
import { TfDetectorClient } from '../../core/tf-detector-client';
import { IoUTracker } from '../../core/IoUTracker';
import { speak, t, translateObjectLabel } from '../../core/speech-i18n';
import { useApp } from '../../AppContext';

const OBSTACLES = new Set(['person', 'chair', 'couch', 'bed', 'dining table', 'backpack', 'suitcase', 'bicycle', 'motorcycle', 'car', 'dog']);

export default function NavigatePage() {
  const { lang } = useApp();
  const [params] = useSearchParams();
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const trackerRef = useRef(new IoUTracker({ minHits: 2, minConfidence: 0.42 }));
  const [nvMode, setNvMode] = useState<'AUTO' | 'ON' | 'OFF'>(params.get('mode')?.toUpperCase() === 'ON' ? 'ON' : 'AUTO');
  const [luminance, setLuminance] = useState(128);
  const [tier, setTier] = useState<MotionTier>('idle');
  const [statusMsg, setStatusMsg] = useState(t('openPath', lang));
  const [detectorStatus, setDetectorStatus] = useState('loading');
  const [error, setError] = useState<string | null>(null);

  const nvActive = nvMode === 'ON' || (nvMode === 'AUTO' && luminance < 42);

  useEffect(() => {
    const cam = CameraSession.getInstance();
    const detector = new TfDetectorClient();
    let engine: AdaptiveFrameEngine | null = null;
    let lastSpokenAt = 0;

    detector.init((res) => {
      const tracks = trackerRef.current.update(res.detections.filter((d) => OBSTACLES.has(d.class.toLowerCase())));
      const center = tracks.find((tr) => {
        const cx = tr.bbox[0] + tr.bbox[2] / 2;
        return cx >= 105 && cx <= 195 && tr.bbox[1] + tr.bbox[3] > 140;
      });
      if (center) {
        const item = translateObjectLabel(center.class, lang);
        const msg = `${t('stopAhead', lang)} (${item})`;
        setStatusMsg(msg);
        if (Date.now() - lastSpokenAt > 4000) {
          speak(msg, lang, { priority: true });
          lastSpokenAt = Date.now();
        }
      } else {
        setStatusMsg(t('openPath', lang));
      }
    }, (s) => setDetectorStatus(s));

    void cam.acquire().then((stream) => {
      if (!videoRef.current) return;
      videoRef.current.srcObject = stream;
      void videoRef.current.play().catch(() => {});
      engine = new AdaptiveFrameEngine(videoRef.current, (pkt) => {
        setLuminance(pkt.luminance);
        setTier(pkt.tier);
        detector.submit(pkt.bitmap, 300, 300);
      });
      engine.start();
    }).catch((err: Error) => setError(err.message));

    return () => {
      engine?.stop();
      detector.dispose();
      cam.release();
    };
  }, [lang]);

  return (
    <section className="feature-page">
      <div className="feature-header">
        <h2>PathGuide & Night Vision</h2>
        <Link to="/" className="btn">{t('backHub', lang)}</Link>
      </div>

      <div className="row">
        {(['AUTO', 'ON', 'OFF'] as const).map((m) => (
          <button key={m} type="button" className={`btn ${nvMode === m ? 'btn-primary' : ''}`} onClick={() => setNvMode(m)}>
            NV: {m}
          </button>
        ))}
        <span className="pill">Luma: {luminance}</span>
        <span className="pill">Gate: {tier}</span>
        <span className={`pill ${detectorStatus === 'ready' ? 'pill-ok' : 'pill-warn'}`}>Worker: {detectorStatus}</span>
      </div>

      <div className="stage">
        <video
          ref={videoRef}
          autoPlay
          playsInline
          muted
          style={nvActive ? { filter: 'brightness(1.85) contrast(1.25) saturate(0.75)' } : undefined}
        />
        <div className="stage-overlay">{statusMsg}</div>
      </div>

      {error && <div className="error-box">{error}</div>}
    </section>
  );
}
