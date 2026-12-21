import { useEffect, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { CameraSession } from '../../core/CameraSession';
import { AdaptiveFrameEngine } from '../../core/AdaptiveFrameEngine';
import { TfDetectorClient } from '../../core/tf-detector-client';
import { IoUTracker, type TrackedObject } from '../../core/IoUTracker';
import { apiClient } from '../../core/api-client';
import { speak, t } from '../../core/speech-i18n';
import { useApp } from '../../AppContext';

export default function ObjectsPage() {
  const { lang } = useApp();
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const trackerRef = useRef(new IoUTracker({ minHits: 2, minConfidence: 0.5 }));
  const [tracks, setTracks] = useState<TrackedObject[]>([]);
  const [threshold, setThreshold] = useState(50);
  const [latencyMs, setLatencyMs] = useState(0);
  const [sceneText, setSceneText] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    trackerRef.current.setMinConfidence(threshold / 100);
  }, [threshold]);

  useEffect(() => {
    const cam = CameraSession.getInstance();
    const detector = new TfDetectorClient();
    let engine: AdaptiveFrameEngine | null = null;

    detector.init((res) => {
      setLatencyMs(res.latencyMs);
      setTracks(trackerRef.current.update(res.detections));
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
  }, []);

  async function inspectScene() {
    if (!videoRef.current) return;
    setError(null);
    try {
      const blob = await CameraSession.getInstance().captureJpegBlob(videoRef.current, 640, 0.72);
      const res = await apiClient.analyzeVision(blob, 'scene', lang);
      setSceneText(`${res.description} (${res.model}, ${res.latencyMs} ms)`);
      speak(res.description, lang, { priority: true });
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Scene inspect failed.');
    }
  }

  return (
    <section className="feature-page">
      <div className="feature-header">
        <h2>Object Detection Pro</h2>
        <Link to="/" className="btn">{t('backHub', lang)}</Link>
      </div>

      <div className="stage">
        <video ref={videoRef} autoPlay playsInline muted />
        <div className="stage-overlay">
          {tracks.length > 0 ? tracks.map((tr) => `${tr.class} (${Math.round(tr.score * 100)}%)`).join(' · ') : 'Scanning scene...'}
        </div>
      </div>

      <div className="row">
        <label className="pill">
          Confidence: {threshold}%
          <input type="range" min={30} max={90} value={threshold} onChange={(e) => setThreshold(Number(e.target.value))} />
        </label>
        <span className="pill">Worker: {latencyMs} ms</span>
        <button type="button" className="btn btn-primary" onClick={() => void inspectScene()}>Inspect Scene (Cloud AI)</button>
      </div>

      {sceneText && <div className="status-box">{sceneText}</div>}
      {error && <div className="error-box">{error}</div>}
    </section>
  );
}
