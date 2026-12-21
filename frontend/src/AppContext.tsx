import React, { createContext, useCallback, useContext, useState } from 'react';
import { getSavedLanguage, saveLanguage } from './core/speech-i18n';
import type { LangCode } from './core/staircase-decision';
import type { ProfileRecord } from './core/api-client';

interface AppContextValue {
  lang: LangCode;
  setLang: (lang: LangCode) => void;
  profile: ProfileRecord | null;
  setProfile: (profile: ProfileRecord | null) => void;
  openProfileModal: () => void;
  openSosModal: () => void;
}

const AppContext = createContext<AppContextValue | null>(null);

export function AppProvider({
  children,
  onOpenProfile,
  onOpenSos,
}: {
  children: React.ReactNode;
  onOpenProfile: () => void;
  onOpenSos: () => void;
}) {
  const [lang, setLangState] = useState<LangCode>(() => getSavedLanguage());
  const [profile, setProfile] = useState<ProfileRecord | null>(null);

  const setLang = useCallback((next: LangCode) => {
    setLangState(next);
    saveLanguage(next);
  }, []);

  return (
    <AppContext.Provider
      value={{
        lang,
        setLang,
        profile,
        setProfile,
        openProfileModal: onOpenProfile,
        openSosModal: onOpenSos,
      }}
    >
      {children}
    </AppContext.Provider>
  );
}

export function useApp(): AppContextValue {
  const ctx = useContext(AppContext);
  if (!ctx) throw new Error('useApp must be used inside AppProvider');
  return ctx;
}
