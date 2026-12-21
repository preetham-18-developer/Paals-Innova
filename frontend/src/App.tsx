import { Suspense, lazy, useState } from 'react';
import { BrowserRouter, Link, Route, Routes } from 'react-router-dom';
import { AppProvider, useApp } from './AppContext';
import { t } from './core/speech-i18n';
import type { LangCode } from './core/staircase-decision';
import { ProfileModal } from './modals/ProfileModal';
import { SosModal } from './modals/SosModal';

// All 7 feature routes lazy-loaded as separate code-split chunks
const HubPage = lazy(() => import('./features/hub/HubPage'));
const VisionPage = lazy(() => import('./features/vision/VisionPage'));
const NavigatePage = lazy(() => import('./features/navigate/NavigatePage'));
const ObjectsPage = lazy(() => import('./features/objects/ObjectsPage'));
const QueuePage = lazy(() => import('./features/queue/QueuePage'));
const CameraCheckPage = lazy(() => import('./features/camera-check/CameraCheckPage'));
const StaircasePage = lazy(() => import('./features/staircase/StaircasePage'));

function HeaderBar() {
  const { lang, setLang, openProfileModal, openSosModal } = useApp();
  return (
    <header className="topbar">
      <Link to="/" className="brand" aria-label="SmartNav Home">
        <span className="brand-dot" aria-hidden="true" />
        <span>SmartNav v2</span>
      </Link>
      <div className="topbar-actions">
        <select
          className="select"
          aria-label="Select Language"
          value={lang}
          onChange={(e) => setLang(e.target.value as LangCode)}
        >
          <option value="en">EN</option>
          <option value="te">తెలుగు</option>
          <option value="hi">हिन्दी</option>
        </select>
        <button className="btn" type="button" onClick={openProfileModal}>{t('profile', lang)}</button>
        <button className="btn btn-danger" type="button" onClick={openSosModal}>{t('emergencySos', lang)}</button>
      </div>
    </header>
  );
}

export function App() {
  const [profileOpen, setProfileOpen] = useState(false);
  const [sosOpen, setSosOpen] = useState(false);

  return (
    <BrowserRouter>
      <AppProvider
        onOpenProfile={() => setProfileOpen(true)}
        onOpenSos={() => setSosOpen(true)}
      >
        <div className="app-shell">
          <HeaderBar />
          <main>
            <Suspense fallback={<div className="panel" style={{ marginTop: 24 }}>Loading module...</div>}>
              <Routes>
                <Route path="/" element={<HubPage />} />
                <Route path="/vision" element={<VisionPage />} />
                <Route path="/navigate" element={<NavigatePage />} />
                <Route path="/objects" element={<ObjectsPage />} />
                <Route path="/queue" element={<QueuePage />} />
                <Route path="/camera-check" element={<CameraCheckPage />} />
                <Route path="/staircase" element={<StaircasePage />} />
              </Routes>
            </Suspense>
          </main>
          <ProfileModal open={profileOpen} onClose={() => setProfileOpen(false)} />
          <SosModal open={sosOpen} onClose={() => setSosOpen(false)} />
        </div>
      </AppProvider>
    </BrowserRouter>
  );
}

export default App;
