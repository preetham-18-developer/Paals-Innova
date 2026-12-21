import { useCallback, useEffect, useState } from 'react';
import { apiClient, type SosAck } from '../core/api-client';
import { speak } from '../core/speech-i18n';
import { useApp } from '../AppContext';

interface Props {
  open: boolean;
  onClose: () => void;
}

/**
 * Calls POST /api/v2/sos on core-platform-service with event_id idempotency.
 * ZERO hardcoded n8n webhook URLs or Twilio credentials in frontend code.
 */
export function SosModal({ open, onClose }: Props) {
  const { lang, profile } = useApp();
  const [phase, setPhase] = useState<'confirm' | 'sending' | 'result'>('confirm');
  const [countdown, setCountdown] = useState(5);
  const [testMode, setTestMode] = useState(true);
  const [phoneOverride, setPhoneOverride] = useState('');
  const [ack, setAck] = useState<SosAck | null>(null);
  const [error, setError] = useState<string | null>(null);

  const dispatchSos = useCallback(async () => {
    setPhase('sending');
    setError(null);
    const eventId = `sos_${crypto.randomUUID()}`;

    let location: { latitude: number; longitude: number; accuracyMeters?: number; capturedAt?: string } | null = null;
    if (navigator.geolocation) {
      location = await new Promise((resolve) => {
        navigator.geolocation.getCurrentPosition(
          (pos) => resolve({
            latitude: pos.coords.latitude,
            longitude: pos.coords.longitude,
            accuracyMeters: pos.coords.accuracy,
            capturedAt: new Date(pos.timestamp).toISOString(),
          }),
          () => resolve(null),
          { timeout: 2500, enableHighAccuracy: true },
        );
      });
    }

    try {
      const res = await apiClient.triggerSos({
        eventId,
        triggerMethod: testMode ? 'safe_test' : 'manual',
        language: lang,
        testMode,
        phoneNumber: phoneOverride.trim() || undefined,
        contactName: profile?.contacts?.[0]?.contactName ?? 'Emergency Contact',
        location,
      });
      setAck(res);
      setPhase('result');
      speak(
        res.testMode
          ? 'Safe test SOS simulated successfully.'
          : 'Emergency SOS accepted for dispatch. Dial 112 if in immediate danger.',
        lang,
        { priority: true },
      );
    } catch (err) {
      setError(err instanceof Error ? err.message : 'SOS dispatch failed. Dial 112 immediately.');
      setPhase('result');
    }
  }, [lang, phoneOverride, profile?.contacts, testMode]);

  useEffect(() => {
    if (!open) {
      setPhase('confirm');
      setCountdown(5);
      setAck(null);
      setError(null);
      return;
    }
    if (phase !== 'confirm') return;
    if (countdown <= 0) {
      void dispatchSos();
      return;
    }
    const timer = window.setTimeout(() => setCountdown((c) => c - 1), 1000);
    return () => window.clearTimeout(timer);
  }, [open, phase, countdown, dispatchSos]);

  if (!open) return null;

  return (
    <div className="modal-backdrop" role="alertdialog" aria-modal="true" aria-labelledby="sos-modal-title">
      <div className="modal-card">
        <div className="modal-head">
          <h3 id="sos-modal-title">Emergency SOS</h3>
          <button className="btn" type="button" onClick={onClose}>Cancel</button>
        </div>

        {phase === 'confirm' && (
          <>
            <p className="muted" style={{ marginTop: 0 }}>
              Dispatches through <strong>core-platform-service</strong> (n8n primary, Twilio WhatsApp fallback) with server-side idempotency.
            </p>
            <div className="field">
              <label htmlFor="sos-phone">Recipient Override (optional if contact saved)</label>
              <input id="sos-phone" className="input" value={phoneOverride} onChange={(e) => setPhoneOverride(e.target.value)} placeholder="+919876543210" />
            </div>
            <label className="row" style={{ marginBottom: 10, cursor: 'pointer' }}>
              <input type="checkbox" checked={testMode} onChange={(e) => setTestMode(e.target.checked)} />
              <span>Safe Test Mode (simulate without sending real alerts)</span>
            </label>
            <div className="countdown-num" aria-live="assertive">{countdown}</div>
            <div className="row" style={{ justifyContent: 'center' }}>
              <button className="btn" type="button" onClick={onClose}>Abort</button>
              <button className="btn btn-danger" type="button" onClick={() => void dispatchSos()}>Send Now</button>
            </div>
          </>
        )}

        {phase === 'sending' && <div className="status-box">Sending SOS event to backend...</div>}

        {phase === 'result' && (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
            {ack && (
              <div className="status-box">
                <div><strong>Status:</strong> {ack.status}</div>
                <div><strong>Event ID:</strong> <code>{ack.eventId}</code></div>
                <div><strong>Location:</strong> {ack.hasLocation ? 'GPS attached' : 'Unavailable'}</div>
                {ack.duplicateSuppressed && <div>Duplicate request safely suppressed.</div>}
              </div>
            )}
            {error && <div className="error-box">{error}</div>}
            <a href="tel:112" className="btn btn-danger" style={{ textAlign: 'center', textDecoration: 'none' }}>
              Dial 112 (Emergency Helpline)
            </a>
            <button className="btn" type="button" onClick={onClose}>Close</button>
          </div>
        )}
      </div>
    </div>
  );
}
