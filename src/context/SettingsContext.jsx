import React, { createContext, useContext, useState, useEffect } from 'react';

const SettingsContext = createContext();

export function SettingsProvider({ children }) {
  const [mode, setMode] = useState(() => {
    try { return localStorage.getItem('sovereign_mode') || 'BASIC'; } catch { return 'BASIC'; }
  });
  const [accentColor, setAccentColor] = useState(() => {
    try { return localStorage.getItem('sovereign_theme') || 'cyan'; } catch { return 'cyan'; }
  });
  const [textSize, setTextSize] = useState(() => {
    try {
      const saved = localStorage.getItem('sovereign_text_scale');
      return saved !== null ? parseInt(saved, 10) : 1;
    } catch { return 1; }
  });

  useEffect(() => {
    const root = document.documentElement;
    root.setAttribute('data-theme', accentColor);
    root.setAttribute('data-text-scale', textSize);
  }, [accentColor, textSize]);

  useEffect(() => { try { localStorage.setItem('sovereign_mode', mode); } catch {} }, [mode]);
  useEffect(() => { try { localStorage.setItem('sovereign_theme', accentColor); } catch {} }, [accentColor]);
  useEffect(() => { try { localStorage.setItem('sovereign_text_scale', String(textSize)); } catch {} }, [textSize]);

  return (
    <SettingsContext.Provider value={{ mode, setMode, accentColor, setAccentColor, textSize, setTextSize }}>
      {children}
    </SettingsContext.Provider>
  );
}

export const useSettings = () => useContext(SettingsContext);