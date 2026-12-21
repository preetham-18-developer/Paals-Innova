import React, { useEffect, useState } from 'react';
import { apiClient, type ContactRecord } from '../core/api-client';
import { useApp } from '../AppContext';
import type { LangCode } from '../core/staircase-decision';

interface Props {
  open: boolean;
  onClose: () => void;
}

/**
 * Syncs strictly with GET/PUT /api/v2/profile and /api/v2/contacts.
 * Zero setInterval localStorage polling.
 */
export function ProfileModal({ open, onClose }: Props) {
  const { lang, setLang, setProfile } = useApp();
  const [displayName, setDisplayName] = useState('');
  const [phoneNumber, setPhoneNumber] = useState('');
  const [preferredLang, setPreferredLang] = useState<LangCode>(lang);
  const [contacts, setContacts] = useState<ContactRecord[]>([]);
  const [contactName, setContactName] = useState('');
  const [contactPhone, setContactPhone] = useState('');
  const [status, setStatus] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    if (!open) return;
    setError(null);
    setStatus(null);
    let cancelled = false;
    void apiClient.getProfile()
      .then((p) => {
        if (cancelled) return;
        setProfile(p);
        setDisplayName(p.displayName);
        setPhoneNumber(p.phoneNumber ?? '');
        setPreferredLang(p.preferredLanguage);
        setContacts(p.contacts ?? []);
      })
      .catch(() => {
        // First-time device may not have a saved profile yet
      });
    return () => { cancelled = true; };
  }, [open, setProfile]);

  if (!open) return null;

  async function handleSaveProfile(e: React.FormEvent) {
    e.preventDefault();
    setBusy(true);
    setError(null);
    setStatus(null);
    try {
      const saved = await apiClient.saveProfile({
        displayName: displayName.trim(),
        phoneNumber: phoneNumber.trim() || undefined,
        preferredLanguage: preferredLang,
        autoDetectLanguage: true,
        wakeWordEnabled: false,
        speechRate: 1.0,
        highContrast: false,
        onboardingCompleted: true,
      });
      setProfile(saved);
      setLang(saved.preferredLanguage);
      setContacts(saved.contacts ?? []);
      setStatus('Profile saved to PostgreSQL.');
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Unable to save profile.');
    } finally {
      setBusy(false);
    }
  }

  async function handleAddContact(e: React.FormEvent) {
    e.preventDefault();
    setBusy(true);
    setError(null);
    setStatus(null);
    try {
      await apiClient.addContact({
        contactName: contactName.trim(),
        phoneE164: contactPhone.trim(),
        relationship: 'Trusted Contact',
        priorityOrder: 1,
        isTestContact: false,
      });
      const updated = await apiClient.listContacts();
      setContacts(updated);
      setContactName('');
      setContactPhone('');
      setStatus('Primary emergency contact saved.');
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Unable to save contact.');
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="modal-backdrop" role="dialog" aria-modal="true" aria-labelledby="profile-modal-title">
      <div className="modal-card">
        <div className="modal-head">
          <h3 id="profile-modal-title">Profile & Emergency Contacts</h3>
          <button className="btn" type="button" onClick={onClose}>Close</button>
        </div>

        <form onSubmit={handleSaveProfile}>
          <div className="field">
            <label htmlFor="prof-name">Display Name</label>
            <input id="prof-name" className="input" value={displayName} onChange={(e) => setDisplayName(e.target.value)} placeholder="Prem" />
          </div>
          <div className="field">
            <label htmlFor="prof-phone">Your Phone (E.164, optional)</label>
            <input id="prof-phone" className="input" value={phoneNumber} onChange={(e) => setPhoneNumber(e.target.value)} placeholder="+919876543210" />
          </div>
          <div className="field">
            <label htmlFor="prof-lang">Preferred Language</label>
            <select id="prof-lang" className="input" value={preferredLang} onChange={(e) => setPreferredLang(e.target.value as LangCode)}>
              <option value="en">English (EN)</option>
              <option value="te">తెలుగు (Telugu)</option>
              <option value="hi">हिन्दी (Hindi)</option>
            </select>
          </div>
          <button className="btn btn-primary" type="submit" disabled={busy}>Save Profile</button>
        </form>

        <hr style={{ margin: '20px 0', border: 0, borderTop: '1px solid var(--border)' }} />

        <form onSubmit={handleAddContact}>
          <div className="field">
            <label htmlFor="ec-name">Primary Emergency Contact Name</label>
            <input id="ec-name" className="input" required value={contactName} onChange={(e) => setContactName(e.target.value)} placeholder="Dr. Rajesh Sharma" />
          </div>
          <div className="field">
            <label htmlFor="ec-phone">Contact Phone (E.164)</label>
            <input id="ec-phone" className="input" required value={contactPhone} onChange={(e) => setContactPhone(e.target.value)} placeholder="+916304982511" />
          </div>
          <button className="btn" type="submit" disabled={busy}>Save Emergency Contact</button>
        </form>

        {contacts.length > 0 && (
          <div style={{ marginTop: 14 }}>
            <div className="muted" style={{ fontWeight: 600, marginBottom: 6 }}>Saved contacts:</div>
            {contacts.map((c) => (
              <div key={c.contactId} className="pill" style={{ marginRight: 6, marginBottom: 6 }}>
                #{c.priorityOrder} {c.contactName} · {c.phoneE164}
              </div>
            ))}
          </div>
        )}

        {status && <div className="status-box" style={{ marginTop: 12 }}>{status}</div>}
        {error && <div className="error-box" style={{ marginTop: 12 }}>{error}</div>}
      </div>
    </div>
  );
}
