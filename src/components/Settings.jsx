import { SecureStorage } from '../utils/secureStorage';
import React, { useState } from 'react';
import { registerPlugin } from '@capacitor/core';
// Directly load the native Android plugin we just fixed!
const SecurityToggle = registerPlugin('SecurityToggle');

export function Settings({ closeSettings, accentColor, setAccentColor, textSize, setTextSize, onNavigate, appMode, setAppMode }) {
    const [masterPin, setMasterPin] = useState(localStorage.getItem('sovereign_pin') || '');

  const handleUpdateMaster = async () => { if(masterPin.length < 4) return alert("PIN must be 4+ digits"); const mk = window.__SOVEREIGN_KEY__ || "SovereignMasterKeyDefault"; await SecureStorage.setItem("sovereign_pin", masterPin, mk); localStorage.setItem('sovereign_pin_hash', await SecureStorage.hashPin(masterPin)); alert("Master PIN Saved. Rebooting..."); window.location.reload(); };

  const [duressPin, setDuressPin] = useState(localStorage.getItem('sovereign_duress_pin') || '');
  const [decoyPin, setDecoyPin] = useState(localStorage.getItem('sovereign_decoy_pin') || '');
  const [wipeLimit, setWipeLimit] = useState(localStorage.getItem('sovereign_wipe_limit') || 'None');
  const [saveStatus, setSaveStatus] = useState('');

  // Developer Mode 4-Tap Logic
  const [devMode, setDevMode] = useState(localStorage.getItem('sovereign_dev_mode') === 'true');
  const [devTaps, setDevTaps] = useState(0);

  const handleDevTap = () => {
    if (devMode) return;
    const newTaps = devTaps + 1;
    if (newTaps >= 4) {
       localStorage.setItem('sovereign_dev_mode', 'true');
       setDevMode(true);
       setDevTaps(0);
       alert("🛠️ Developer Mode Unlocked.");
    } else {
       setDevTaps(newTaps);
    }
  };

  const handleUpdateDuress = async () => {
    if (duressPin.length < 4) return alert("PIN must be 4+ digits.");
    const mk = window.__SOVEREIGN_KEY__ || "SovereignMasterKeyDefault";
    await SecureStorage.setItem("sovereign_duress_pin", duressPin, mk);
    localStorage.setItem('sovereign_duress_hash', await SecureStorage.hashPin(duressPin));
    alert("Duress PIN Locked in Vault. Rebooting...");
    window.location.reload();
  };

  const handleDisableDuress = async () => {
      const mk = window.__SOVEREIGN_KEY__ || "SovereignMasterKeyDefault";
      await SecureStorage.setItem("sovereign_duress_pin", "", mk);
      localStorage.removeItem('sovereign_duress_hash');
      alert("Duress PIN Disabled. Rebooting...");
      window.location.reload();
    };

  const handleUpdateDecoy = async () => {
    if (decoyPin.length < 4) return alert("PIN must be 4+ digits.");
    const mk = window.__SOVEREIGN_KEY__ || "SovereignMasterKeyDefault";
    await SecureStorage.setItem("sovereign_decoy_pin", decoyPin, mk);
    localStorage.setItem('sovereign_decoy_hash', await SecureStorage.hashPin(decoyPin));
    alert("Decoy PIN Locked in Vault. Rebooting...");
    window.location.reload();
  };

  const handleDisableDecoy = async () => {
      const mk = window.__SOVEREIGN_KEY__ || "SovereignMasterKeyDefault";
      await SecureStorage.setItem("sovereign_decoy_pin", "", mk);
      localStorage.removeItem('sovereign_decoy_hash');
      alert("Decoy PIN Disabled. Rebooting...");
      window.location.reload();
    };

  const handleUpdateWipeLimit = (limit) => {
    setWipeLimit(limit);
    localStorage.setItem('sovereign_wipe_limit', limit);
    localStorage.setItem('sovereign_failed_attempts', '0');
  };

  const toggleShield = async () => {
    try {
      const isCurrentlyOff = localStorage.getItem('sovereign_allow_screenshots') === 'true';
      if (isCurrentlyOff) {
        await SecurityToggle.enableSecureFlag();
        localStorage.setItem('sovereign_allow_screenshots', 'false');
        alert("🛡️ Shields UP: Screenshots & screen recording blocked.");
      } else {
        await SecurityToggle.disableSecureFlag();
        localStorage.setItem('sovereign_allow_screenshots', 'true');
        alert("⚠️ Shields DOWN: Screenshots allowed for debugging.");
      }
      window.location.reload();
    } catch (error) {
      // If it fails now, it will explicitly tell you WHY instead of failing silently!
      alert("Native OS Link Failed: " + error.message);
    }
  };

  const switchMode = (mode) => {
    setAppMode(mode);
    localStorage.setItem('sovereign_mode', mode);
  };

  const themes = [
    { id: 'cyan', label: 'Cyber' },
    { id: 'emerald', label: 'Matrix' },
    { id: 'amber', label: 'Hazmat' },
    { id: 'rose', label: 'Stealth' }
  ];

  return (
    <div className="fixed inset-0 bg-black/95 backdrop-blur-xl z-[9999] p-6 animate-fadeIn flex flex-col overflow-y-auto">
    
    
      <div className="flex items-center justify-between gap-3 pb-5 border-b border-zinc-800 shrink-0">
        <div onClick={handleDevTap} className="cursor-pointer min-w-0">
          <h2 className="text-xl font-semibold text-zinc-100 flex items-center gap-2">
            <span>⚙️</span> Settings
          </h2>
          <p className="text-xs text-zinc-500">Security, mode and appearance</p>
        </div>
        <button onClick={closeSettings} className="sov-btn sov-btn-secondary sov-btn-sm shrink-0">Close</button>
      </div>

      <div className="flex flex-col gap-6 py-6 pb-20">
        <button onClick={() => { closeSettings(); onNavigate('mesh_protocol'); }} className="sov-btn sov-btn-block sov-btn-lg bg-emerald-900/20 border-emerald-900/50 text-emerald-300">
          <span>📡</span> Field manual
        </button>

        <div className="p-4 bg-zinc-900/50 border border-zinc-800 rounded-2xl flex flex-col gap-4">
          <h4 className="text-sm font-semibold text-zinc-200">App mode</h4>
          <div className="flex gap-2">
             <button onClick={() => switchMode('BASIC')} className={`sov-btn flex-1 ${appMode === 'BASIC' ? 'bg-zinc-100 text-black' : 'sov-btn-secondary'}`}>Basic</button>
             <button onClick={() => switchMode('EXPERT')} className={`sov-btn flex-1 ${appMode === 'EXPERT' ? 'bg-zinc-100 text-black' : 'sov-btn-secondary'}`}>Expert</button>
          </div>
          <p className="text-xs text-zinc-400 leading-relaxed">
            Basic shows everyday tools. Expert adds the ones that need Shizuku or root access.
          </p>
        </div>

        
        {/* Master PIN */}
        <div className="p-4 bg-zinc-900/50 border border-zinc-800 rounded-2xl flex flex-col gap-4 shadow-inner">
          <div className="flex items-center justify-between gap-2">
            <h4 className="text-sm font-semibold text-zinc-200 flex items-center gap-2">
              <span>🔑</span> Master PIN
            </h4>
            <span className="text-[10px] font-semibold bg-zinc-950 border border-zinc-800 text-cyan-400 px-2.5 py-1 rounded-full shrink-0">Active</span>
          </div>
          <p className="text-xs text-zinc-400 leading-relaxed">
            Your main unlock code. You'll enter it on the lock screen.
          </p>
          <div className="flex gap-2">
            <input type="password" value={masterPin} onChange={(e) => setMasterPin(e.target.value)} placeholder="4+ digits" className="flex-grow bg-black border border-zinc-700 rounded-xl px-4 py-3 text-sm font-mono text-zinc-300 focus:outline-none focus:border-cyan-500" />
            <button onClick={handleUpdateMaster} className="sov-btn sov-btn-sm bg-cyan-900/30 border-800 text-cyan-400 border-cyan-800">Save</button>
          </div>
        </div>

        <div className="p-4 bg-zinc-900/50 border border-red-900/30 rounded-2xl flex flex-col gap-4 shadow-inner">
          <div className="flex items-center justify-between gap-2">
            <h4 className="text-sm font-semibold text-red-400 flex items-center gap-2">
              <span>⚠️</span> Duress PIN
            </h4>
            <span className="text-[10px] font-semibold bg-zinc-950 border border-zinc-800 text-zinc-400 px-2.5 py-1 rounded-full shrink-0">
              {localStorage.getItem('sovereign_duress_pin') ? 'Active' : 'Off'}
            </span>
          </div>
          <p className="text-xs text-zinc-400 leading-relaxed">
            Entering this PIN wipes everything on the device. Use it if you're being forced to unlock.
          </p>
          <div className="flex gap-2">
            <input type="password" value={duressPin} onChange={(e) => setDuressPin(e.target.value)} placeholder="4+ digits" className="flex-grow bg-black border border-red-900/50 rounded-xl px-4 py-3 text-sm font-mono text-red-400 focus:outline-none focus:border-red-500" />
            <button onClick={handleUpdateDuress} className="sov-btn sov-btn-sm bg-red-900/30 border-red-800 text-red-400">Save</button>
            <button onClick={handleDisableDuress} className="sov-btn sov-btn-secondary sov-btn-sm">Turn off</button>
          </div>
        </div>

        <div className="p-4 bg-zinc-900/50 border border-blue-900/30 rounded-2xl flex flex-col gap-4 shadow-inner">
          <div className="flex items-center justify-between gap-2">
            <h4 className="text-sm font-semibold text-blue-400 flex items-center gap-2">
              <span>👻</span> Decoy PIN
            </h4>
            <span className="text-[10px] font-semibold bg-zinc-950 border border-zinc-800 text-zinc-400 px-2.5 py-1 rounded-full shrink-0">
              {localStorage.getItem('sovereign_decoy_pin') ? 'Active' : 'Off'}
            </span>
          </div>
          <p className="text-xs text-zinc-400 leading-relaxed">
            This PIN opens the app in Decoy Mode, where sensitive screens look empty or show fake errors.
          </p>
          <div className="flex gap-2">
            <input type="password" value={decoyPin} onChange={(e) => setDecoyPin(e.target.value)} placeholder="4+ digits" className="flex-grow bg-black border border-blue-900/50 rounded-xl px-4 py-3 text-sm font-mono text-blue-400 focus:outline-none focus:border-blue-500" />
            <button onClick={handleUpdateDecoy} className="sov-btn sov-btn-sm bg-blue-900/30 border-blue-800 text-blue-400">Save</button>
            <button onClick={handleDisableDecoy} className="sov-btn sov-btn-secondary sov-btn-sm">Turn off</button>
          </div>
        </div>

        <div className="p-4 bg-zinc-900/50 border border-zinc-800 rounded-2xl flex flex-col gap-4">
          <h4 className="text-sm font-semibold text-zinc-200">Wipe after failed attempts</h4>
          <p className="text-xs text-zinc-400 leading-relaxed">
            Wipe everything after this many wrong PINs.
          </p>
          <div className="grid grid-cols-4 gap-2">
            {[['None', 'Off'], ['3', '3'], ['6', '6'], ['9', '9']].map(([value, label]) => (
              <button
                key={value}
                onClick={() => handleUpdateWipeLimit(value)}
                className={`sov-chip !px-2 ${wipeLimit === value ? 'bg-red-900 text-white border-red-500' : ''}`}
              >
                {label}
              </button>
            ))}
          </div>
        </div>

        <div className="p-4 bg-zinc-900/50 border border-zinc-800 rounded-2xl flex flex-col gap-4">
          <h4 className="text-sm font-semibold text-zinc-200">Accent color</h4>
          <div className="flex gap-2 overflow-x-auto no-scrollbar pb-2">
            {themes.map(t => (
              <button key={t.id} onClick={() => { setAccentColor(t.id); localStorage.setItem('sovereign_theme', t.id); }} className={`sov-chip ${accentColor === t.id ? 'bg-black text-white border-2 border-white' : ''}`}>{t.label}</button>
            ))}
          </div>
        </div>

        <div className="p-4 bg-zinc-900/50 border border-zinc-800 rounded-2xl flex flex-col gap-4">
          <h4 className="text-sm font-semibold text-zinc-200">Text size</h4>
          <input type="range" min="0" max="2" step="1" value={textSize} onChange={(e) => { setTextSize(parseInt(e.target.value, 10)); localStorage.setItem('sovereign_text_scale', e.target.value); }} className="w-full h-2 bg-zinc-800 rounded-lg appearance-none cursor-pointer accent-cyan-500" />
          <div className="flex justify-between text-[11px] text-zinc-500 font-medium"><span>Small</span><span>Normal</span><span>Large</span></div>
        </div>

        {devMode && (
          <div className="p-4 bg-zinc-900/50 border border-emerald-900/30 rounded-2xl flex items-center justify-between gap-3 shadow-md">
            <div className="min-w-0">
              <h4 className="text-sm font-semibold text-emerald-300 flex items-center gap-2">
                <span>🔒</span> Screenshot shield
              </h4>
              <p className="text-xs text-zinc-500 pt-1">Block screenshots and screen recording</p>
            </div>
            <button onClick={toggleShield} className={`sov-btn sov-btn-sm shrink-0 ${localStorage.getItem('sovereign_allow_screenshots') === 'true' ? 'bg-amber-950 text-amber-400 border-amber-800' : 'bg-emerald-500 text-black border-emerald-400'}`}>
              {localStorage.getItem('sovereign_allow_screenshots') === 'true' ? 'Enable' : 'Disable'}
            </button>
          </div>
        )}

        <button onClick={() => { closeSettings(); onNavigate('support'); }} className="sov-btn sov-btn-secondary sov-btn-block sov-btn-lg mb-10">
          <span>☕</span> Support the creator
        </button>

      </div>
    </div>
  );
}

export default Settings;
