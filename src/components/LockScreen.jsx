import React, { useState, useRef, useEffect } from "react";
import { SecureStorage } from "../utils/secureStorage";

const MAX_PIN_LENGTH = 15;
const MIN_PIN_LENGTH = 4;
// How long to wait after the last keypress before declaring the PIN wrong.
// Short enough to feel responsive, long enough that a 6+ digit PIN can be
// typed without the entry being wiped out from under the user.
const COMMIT_DELAY_MS = 900;

const NUM_KEYS = [1, 2, 3, 4, 5, 6, 7, 8, 9];

const KEY_BASE =
  "aspect-square w-full rounded-full flex items-center justify-center " +
  "transition-transform duration-100 active:scale-95 " +
  "focus:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent-text)] " +
  "focus-visible:ring-offset-2 focus-visible:ring-offset-black";

const KEY_NUMBER = `${KEY_BASE} bg-zinc-900 border border-zinc-800 text-white text-[26px] font-medium shadow-lg active:bg-zinc-800`;
const KEY_UTILITY = `${KEY_BASE} bg-transparent border border-zinc-900 text-zinc-400 active:bg-zinc-900`;

export function LockScreen({ onUnlock }) {
  const [pinEntry, setPinEntry] = useState("");
  const [errorShake, setErrorShake] = useState(false);
  const [showInfo, setShowInfo] = useState(false);
  const commitTimerRef = useRef(null);

  const clearCommitTimer = () => {
    if (commitTimerRef.current) {
      clearTimeout(commitTimerRef.current);
      commitTimerRef.current = null;
    }
  };

  useEffect(() => clearCommitTimer, []);

  // Catastrophic wipe. Kept byte-for-byte compatible with the original:
  // scramble the encrypted keys first so even a forensic read of flash
  // yields nothing, then drop localStorage, sessionStorage and IndexedDB.
  const executeProtocol = async () => {
    clearCommitTimer();

    try {
      for (let i = 0; i < localStorage.length; i++) {
        const k = localStorage.key(i);
        if (k && k.startsWith("sec_")) {
          localStorage.setItem(
            k,
            window.crypto.getRandomValues(new Uint32Array(1))[0].toString(16)
          );
        }
      }
      localStorage.clear();
      sessionStorage.clear();

      if (window.indexedDB && window.indexedDB.databases) {
        const dbs = await window.indexedDB.databases();
        for (const db of dbs) {
          if (db.name) window.indexedDB.deleteDatabase(db.name);
        }
      }
    } catch (e) {
      /* best effort - nothing left to protect */
    }

    // Build the wipe screen with DOM APIs instead of an innerHTML string.
    // Cleaner (no HTML parser, no injection surface), and avoids long
    // quote/html concatenations that some static scanners mis-tokenise.
    const wipeScreen = document.createElement("div");
    wipeScreen.style.cssText =
      "position:fixed;inset:0;background:#000;display:flex;" +
      "flex-direction:column;align-items:center;justify-content:center;" +
      "gap:8px;padding:32px;text-align:center;font-family:ui-sans-serif," +
      "system-ui,-apple-system,sans-serif;";

    const wipedTitle = document.createElement("div");
    wipedTitle.textContent = "All data wiped";
    wipedTitle.style.cssText =
      "font-size:15px;font-weight:600;color:#e4e4e7;letter-spacing:-0.01em;";

    const restartingText = document.createElement("div");
    restartingText.textContent = "Restarting\u2026";
    restartingText.style.cssText = "font-size:12px;color:#52525b;";

    wipeScreen.appendChild(wipedTitle);
    wipeScreen.appendChild(restartingText);

    document.body.textContent = "";
    document.body.appendChild(wipeScreen);

    setTimeout(() => {
      window.location.reload();
    }, 5000);
  };

  // Returns true if the candidate matched a PIN (and handled the unlock).
  const resolvePin = async (candidate) => {
    const inputHash = await SecureStorage.hashPin(candidate);
    const masterHash =
      localStorage.getItem("sovereign_pin_hash") ||
      (await SecureStorage.hashPin("0000"));
    const duressHash = localStorage.getItem("sovereign_duress_hash");
    const decoyHash = localStorage.getItem("sovereign_decoy_hash");

    // 1. Master PIN
    if (inputHash === masterHash) {
      clearCommitTimer();
      window.__SOVEREIGN_KEY__ = candidate;
      sessionStorage.setItem("RAW_SESSION_STATE", "ARMED");
      localStorage.setItem("sovereign_failed_attempts", "0");
      window.dispatchEvent(new Event("secure_session_update"));
      onUnlock();
      return true;
    }

    // 2. Duress PIN — dead man's switch
    if (duressHash && inputHash === duressHash) {
      clearCommitTimer();
      executeProtocol();
      return true;
    }

    // 3. Decoy PIN — plausible deniability
    if (decoyHash && inputHash === decoyHash) {
      clearCommitTimer();
      window.__SOVEREIGN_KEY__ = candidate;
      sessionStorage.setItem("RAW_SESSION_STATE", "DECOY");
      localStorage.setItem("sovereign_failed_attempts", "0");
      window.dispatchEvent(new Event("secure_session_update"));
      onUnlock();
      return true;
    }

    return false;
  };

  const evaluateFailure = (candidate) => {
    if (candidate.length < MIN_PIN_LENGTH) return;

    const wipeLimit = localStorage.getItem("sovereign_wipe_limit") || "None";
    const attempts =
      parseInt(localStorage.getItem("sovereign_failed_attempts") || "0", 10) + 1;
    localStorage.setItem("sovereign_failed_attempts", attempts.toString());

    if (wipeLimit !== "None" && attempts >= parseInt(wipeLimit, 10)) {
      executeProtocol();
      return;
    }

    setErrorShake(true);
    setTimeout(() => {
      setPinEntry("");
      setErrorShake(false);
    }, 420);
  };

  const handleKeyPress = async (digit) => {
    if (pinEntry.length >= MAX_PIN_LENGTH) return;
    clearCommitTimer();

    const candidate = pinEntry + digit;
    setPinEntry(candidate);

    const matched = await resolvePin(candidate);
    if (matched) return;

    commitTimerRef.current = setTimeout(() => {
      evaluateFailure(candidate);
    }, COMMIT_DELAY_MS);
  };

  const handleBackspace = () => {
    clearCommitTimer();
    setPinEntry((prev) => prev.slice(0, -1));
  };

  const handleClear = () => {
    clearCommitTimer();
    setPinEntry("");
  };

  // Dynamic dot row: always shows at least 4 slots, grows to match longer
  // PINs, and collapses to an overflow counter past 8 so the row never
  // runs off the edge of a narrow screen.
  const dotCount = Math.min(
    Math.max(MIN_PIN_LENGTH, pinEntry.length),
    8
  );
  const overflow = pinEntry.length > 8 ? pinEntry.length - 8 : 0;

  return (
    <div className="fixed inset-0 z-50 bg-black select-none font-sans flex flex-col overflow-hidden">
      {/* Ambient backdrop — pure CSS, no network images */}
      <div
        aria-hidden="true"
        className="absolute inset-0 pointer-events-none"
        style={{
          background:
            "radial-gradient(620px 440px at 50% -8%, rgba(255,255,255,0.055), transparent 70%), " +
            "radial-gradient(720px 520px at 50% 112%, rgba(255,255,255,0.03), transparent 70%)",
        }}
      />

      {/* ---------- Header ---------- */}
      <div className="relative flex flex-col items-center pt-14 px-8 shrink-0">
        <div className="w-16 h-16 rounded-2xl overflow-hidden border border-zinc-800 bg-zinc-950 flex items-center justify-center shadow-lg">
          <img
            src="/app_icon.jpg"
            alt=""
            className="w-full h-full object-cover"
            onError={(e) => {
              const img = e.currentTarget;
              if (!img.dataset.fallback) {
                img.dataset.fallback = "1";
                img.src = "/sovereign_logo.jpg";
              } else {
                img.style.display = "none";
              }
            }}
          />
        </div>

        <h1 className="mt-5 text-2xl font-semibold tracking-tight text-white">
          Sovereign Tools
        </h1>
        <p className="mt-1.5 text-sm text-zinc-400">
          Enter your PIN to continue
        </p>
      </div>

      {/* ---------- Keypad ---------- */}
      <div className="relative flex-1 flex flex-col items-center justify-center px-6 py-6 min-h-0">
        {/* PIN dots */}
        <div
          className={`flex items-center justify-center gap-3 h-8 mb-9 ${
            errorShake ? "animate-shake" : ""
          }`}
        >
          {Array.from({ length: dotCount }).map((_, i) => {
            const filled = i < pinEntry.length;
            return (
              <span
                key={i}
                className={
                  filled
                    ? "block w-3 h-3 rounded-full bg-[var(--accent-text)] scale-110 transition-all duration-150"
                    : "block w-2.5 h-2.5 rounded-full border border-zinc-700 transition-all duration-150"
                }
              />
            );
          })}
          {overflow > 0 && (
            <span className="ml-1 text-[11px] font-medium text-zinc-400">
              +{overflow}
            </span>
          )}
        </div>

        {/* 3 x 4 pad */}
        <div className="grid grid-cols-3 gap-3 w-full max-w-[268px]">
          {NUM_KEYS.map((n) => (
            <button
              key={n}
              type="button"
              onClick={() => handleKeyPress(String(n))}
              className={KEY_NUMBER}
            >
              {n}
            </button>
          ))}

          {/* Bottom row: Clear · 0 · Backspace */}
          <button
            type="button"
            onClick={handleClear}
            className={KEY_UTILITY}
            aria-label="Clear PIN"
          >
            <span className="text-[13px] font-medium">Clear</span>
          </button>

          <button
            type="button"
            onClick={() => handleKeyPress("0")}
            className={KEY_NUMBER}
          >
            0
          </button>

          <button
            type="button"
            onClick={handleBackspace}
            className={KEY_UTILITY}
            aria-label="Delete last digit"
          >
            <span className="text-[22px] leading-none">⌫</span>
          </button>
        </div>
      </div>

      {/* ---------- Footer ---------- */}
      <div className="relative flex flex-col items-center pb-8 px-6 shrink-0">
        <button
          type="button"
          onClick={() => setShowInfo((v) => !v)}
          className="text-[12px] font-medium text-zinc-500 hover:text-zinc-300 transition-colors px-4 py-2 rounded-full"
        >
          {showInfo ? "Hide details" : "How this works"}
        </button>

        {showInfo && (
          <div className="w-full max-w-sm mt-2 rounded-2xl border border-zinc-800 bg-zinc-950/80 backdrop-blur p-4 animate-fadeIn">
            <p className="text-[12px] leading-relaxed text-zinc-400 text-center">
              Everything runs offline. Your PIN and keys stay on this device, and
              failed attempts are counted locally.
            </p>
          </div>
        )}
      </div>
    </div>
  );
}