import { useEffect, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { CameraSession } from '../../core/CameraSession';
import { AdaptiveFrameEngine } from '../../core/AdaptiveFrameEngine';
import { TfDetectorClient } from '../../core/tf-detector-client';
import { IoUTracker } from '../../core/IoUTracker';
import { speak, t } from '../../core/speech-i18n';
import { useApp } from '../../AppContext';

type DistanceState = 'CLEAR' | 'TOO_CLOSE' | 'OPTIMAL' | 'TOO_FAR';

export default function QueuePage() {
  const { lang } = useApp();
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const trackerRef = useRef(new IoUTracker({ iouThreshold: 0.28, maxMisses: 6, minHits: 2, minConfidence: 0.4 }));
  const distRef = useRef<DistanceState>('CLEAR');
  const proxRef = useRef(0.5);
  const [roiMode, setRoiMode] = useState<'center' | 'full'>('center');
  const [inQueue, setInQueue] = useState(0);
  const [totalVisible, setTotalVisible] = useState(0);
  const [distState, setDistState] = useState<DistanceState>('CLEAR');
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    const cam = CameraSession.getInstance();
    const detector = new TfDetectorClient();
    let engine: AdaptiveFrameEngine | null = null;
    let lastSpokenAt = 0;

    detector.init((res) => {
      const people = trackerRef.current.update(res.detections.filter((d) => d.class === 'person'));
      const minX = roiMode === 'center' ? 66 : 0;
      const maxX = roiMode === 'center' ? 234 : 300;
      const queue = people
        .filter((p) => p.centroid[0] >= minX && p.centroid[0] <= maxX)
        .sort((a, b) => b.groundY - a.groundY);

      setTotalVisible(people.length);
      setInQueue(queue.length);

      let next: DistanceState = 'CLEAR';
      if (queue.length > 0) {
        const front = queue[0];
        const normH = Math.min(1, front.bbox[3] / 300);
        const normG = Math.min(1, front.groundY / 300);
        proxRef.current = 0.4 * (0.65 * normH + 0.35 * normG) + 0.6 * proxRef.current;
        const p = proxRef.current;
        const cur = distRef.current;
        if (cur === 'TOO_CLOSE') next = p <= 0.57 ? 'OPTIMAL' : 'TOO_CLOSE';
        else if (cur === 'TOO_FAR') next = p >= 0.38 ? 'OPTIMAL' : 'TOO_FAR';
        else next = p >= 0.64 ? 'TOO_CLOSE' : p <= 0.33 ? 'TOO_FAR' : 'OPTIMAL';
      } else {
        proxRef.current = 0.5;
      }

      if (next !== distRef.current) {
        distRef.current = next;
        setDistState(next);
        if (Date.now() - lastSpokenAt > 3500) {
          if (next === 'TOO_CLOSE') speak(t('tooClose', lang), lang, { priority: true });
          else if (next === 'TOO_FAR') speak(t('tooFar', lang), lang, { priority: true });
          else if (next === 'OPTIMAL') speak(t('optimalDist', lang), lang);
          lastSpokenAt = Date.now();
        }
      }
    });

    void cam.acquire().then((stream) => {
      if (!videoRef.current) return;
      videoRef.current.srcObject = stream;
      void videoRef.current.play().catch(() => {});
      engine = new AdaptiveFrameEngine(videoRef.current, (pkt) => {
        detector.submit(pkt.bitmap, 300, 300);
      });
      engine.start();
    }).catch((err: Error) => setError(err.message));

    return () => {
      engine?.stop();
      detector.dispose();
      cam.release();
    };
  }, [lang, roiMode]);

  return (
    <section className="feature-page">
      <div className="feature-header">
        <h2>Queue Detection</h2>
        <Link to="/" className="btn">{t('backHub', lang)}</Link>
      </div>

      <div className="row">
        <span className="pill">In Queue: {inQueue}</span>
        <span className="pill">Visible: {totalVisible}</span>
        <span className={`pill ${distState === 'TOO_CLOSE' ? 'pill-err' : distState === 'OPTIMAL' ? 'pill-ok' : 'pill-warn'}`}>
          Distance: {distState}
        </span>
        <button type="button" className="btn" onClick={() => setRoiMode((m) => (m === 'center' ? 'full' : 'center'))}>
          Corridor: {roiMode.toUpperCase()}
        </button>
      </div>

      <div className="stage">
        <video ref={videoRef} autoPlay playsInline muted />
        <div className="stage-overlay">Queue corridor: {roiMode} · Front distance: {distState}</div>
      </div>

      {error && <div className="error-box">{error}</div>}
    </section>
  );
}
