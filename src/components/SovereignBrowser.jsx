import { Filesystem, Directory } from '@capacitor/filesystem';
import React, { useState, useEffect, useRef } from 'react';
import { registerPlugin } from '@capacitor/core';

const StealthBrowser = registerPlugin('StealthBrowser');
const SovereignMediaDownloader = registerPlugin('SovereignMediaDownloader');
const ScreenRecorder = registerPlugin('ScreenRecorder');

export function SovereignBrowser({ onNavigate }) {
    const [tabs, setTabs] = useState([{ id: 1, title: 'New Tab', url: 'https://' }]);
    const [activeTabId, setActiveTabId] = useState(1);
    
    // Security & Proxy State
    const [autoNuke, setAutoNuke] = useState(true);
    const [proxyEnabled, setProxyEnabled] = useState(false);
    const [proxyHost, setProxyHost] = useState('127.0.0.1');
    const [proxyPort, setProxyPort] = useState('9050');

    const [ripState, setRipState] = useState({ active: false, stage: '', percent: 0, filename: '' });

    const [vaultKey, setVaultKey] = useState('');
    const [bookmarks, setBookmarks] = useState([]);
    const [isUnlocked, setIsUnlocked] = useState(false);
    const [recording, setRecording] = useState(false);

    // --- Ad blocker state ------------------------------------------------
    const [adBlockEnabled, setAdBlockEnabled] = useState(true);
    const [adBlockAllowHosts, setAdBlockAllowHosts] = useState(() => {
        try { return JSON.parse(localStorage.getItem('sovereign_adblock_allow') || '[]'); }
        catch { return []; }
    });
    const [blockedCount, setBlockedCount] = useState(0);

    // Graceful call helper — the new native methods may not exist on an APK
    // that hasn't been rebuilt yet; calling .setAdBlock() on a plugin proxy
    // without the method throws synchronously, so wrap it.
    const safeCall = (name, args = {}) => {
        try {
            const fn = StealthBrowser[name];
            if (typeof fn !== 'function') return Promise.resolve(null);
            const p = fn.call(StealthBrowser, args);
            return (p && typeof p.catch === 'function') ? p.catch(() => null) : Promise.resolve(p);
        } catch (e) { return Promise.resolve(null); }
    };

    const activeTab = tabs.find(t => t.id === activeTabId);
    const activeHost = React.useMemo(() => {
        try { return new URL(activeTab?.url || '').hostname; }
        catch { return ''; }
    }, [activeTab?.url]);

    const toggleAllowCurrentSite = () => {
        if (!activeHost) return;
        setAdBlockAllowHosts(prev =>
            prev.includes(activeHost)
                ? prev.filter(h => h !== activeHost)
                : [...prev, activeHost]
        );
    };

    useEffect(() => {
        try { localStorage.setItem('sovereign_adblock_allow', JSON.stringify(adBlockAllowHosts)); }
        catch {}
        safeCall('setAdBlockAllowlist', { hosts: adBlockAllowHosts });
    }, [adBlockAllowHosts]);

    useEffect(() => {
        safeCall('setAdBlock', { enabled: adBlockEnabled });
    }, [adBlockEnabled]);

    useEffect(() => {
        const t = setInterval(async () => {
            const s = await safeCall('getAdBlockStats');
            if (s && typeof s.blockedTotal === 'number') setBlockedCount(s.blockedTotal);
        }, 2000);
        return () => clearInterval(t);
    }, []);

    const activeTabIdRef = useRef(activeTabId);
    useEffect(() => { activeTabIdRef.current = activeTabId; }, [activeTabId]);

    const getCryptoKey = async (password) => {
        const enc = new TextEncoder();
        const keyMaterial = await crypto.subtle.importKey("raw", enc.encode(password), { name: "PBKDF2" }, false, ["deriveKey"]);
        return await crypto.subtle.deriveKey(
            { name: "PBKDF2", salt: enc.encode("sovereign_salt_99"), iterations: 100000, hash: "SHA-256" },
            keyMaterial, { name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]
        );
    };

    const unlockVault = async () => {
        if (!vaultKey) return;
        try {
            const savedEnc = localStorage.getItem('sovereign_bookmarks_enc');
            if (!savedEnc) { setIsUnlocked(true); return; }
            const binaryString = atob(savedEnc);
            const combined = new Uint8Array(binaryString.length);
            for (let i = 0; i < binaryString.length; i++) combined[i] = binaryString.charCodeAt(i);
            const key = await getCryptoKey(vaultKey);
            const decryptedBuffer = await crypto.subtle.decrypt({ name: "AES-GCM", iv: combined.slice(0, 12) }, key, combined.slice(12));
            setBookmarks(JSON.parse(new TextDecoder().decode(decryptedBuffer)));
            setIsUnlocked(true);
        } catch (e) { alert("❌ Decryption Failed. Incorrect Vault Key."); }
    };

    const startScreenRecord = async () => {
        if (!vaultKey) { alert("Set vault key first"); return; }
        try {
            await ScreenRecorder.requestPermission();
            await ScreenRecorder.start({
                vaultKey,
                filename: `screen_${Date.now()}`
            });
            setRecording(true);
        } catch (e) {
            alert("Screen record failed:\n\n" + (e.message || String(e)));
        }
    };

    const stopScreenRecord = async () => {
        try {
            const result = await ScreenRecorder.stop();
            setRecording(false);
            if (result && result.success) {
                window.dispatchEvent(new Event('sovereign_media_updated'));
                alert("✅ Screen capture saved to vault: " + result.filename);
            } else {
                alert("Recording failed:\n\n" + (result && result.error ? result.error : 'unknown'));
            }
        } catch (e) {
            setRecording(false);
            alert("Stop failed:\n\n" + (e.message || String(e)));
        }
    };

    const handleNavigate = async (targetUrl, tabId = null) => {
        let finalUrl = targetUrl.trim();
        if (!finalUrl.startsWith('http')) finalUrl = 'https://' + finalUrl;

        const targetTabId = tabId || activeTabIdRef.current;
        const mergedTabs = tabs.map(t => t.id === targetTabId
            ? { ...t, url: finalUrl, title: finalUrl.replace(/^https?:\/\//, '').split('/')[0] }
            : t);
        setTabs(mergedTabs);

        try {
            const result = await StealthBrowser.openNative({
                url: finalUrl,
                tabs: mergedTabs,
                activeTabId: targetTabId,
                autoNuke,
                proxyHost: proxyEnabled ? proxyHost : "",
                proxyPort: proxyEnabled ? parseInt(proxyPort) : 0
            });
            if (result && Array.isArray(result.tabs) && result.tabs.length > 0) {
                setTabs(result.tabs);
                if (result.activeTabId) setActiveTabId(result.activeTabId);
            }
        } catch (e) {
            console.log("openNative failed:", e);
        }
    };

    const createNewTab = () => {
        setTabs(prev => [...prev, { id: Date.now(), title: 'New Tab', url: 'https://' }]);
    };

    const closeTab = (id, e) => {
        e.stopPropagation();
        if (tabs.length === 1) { setTabs([{ id: Date.now(), title: 'New Tab', url: 'https://' }]); return; }
        const remaining = tabs.filter(t => t.id !== id);
        setTabs(remaining);
        if (activeTabId === id) setActiveTabId(remaining[0].id);
    };

    // --- BACKGROUND EVENT LISTENERS ---
    useEffect(() => {
        // 1. Silently update tab URL when browsing natively
        const syncListener = StealthBrowser.addListener('onUrlSync', (info) => {
            setTabs(prev => prev.map(t => t.id === activeTabIdRef.current ? { ...t, url: info.url, title: info.url.replace(/^https?:\/\//, '').substring(0, 15) } : t));
        });

        // 2. Silently save bookmarks when tapped natively
        const bookmarkListener = StealthBrowser.addListener('onBookmark', async (info) => {
            setBookmarks(prev => {
                const updated = prev.includes(info.url) ? prev : [...prev, info.url];
                (async () => {
                    try {
                        const key = await getCryptoKey(vaultKey);
                        const iv = crypto.getRandomValues(new Uint8Array(12));
                        const encryptedBuffer = await crypto.subtle.encrypt({ name: "AES-GCM", iv: iv }, key, new TextEncoder().encode(JSON.stringify(updated)));
                        const combined = new Uint8Array(iv.length + encryptedBuffer.byteLength);
                        combined.set(iv, 0); combined.set(new Uint8Array(encryptedBuffer), iv.length);
                        let binaryStr = "";
                        for (let i = 0; i < combined.byteLength; i++) binaryStr += String.fromCharCode(combined[i]);
                        localStorage.setItem('sovereign_bookmarks_enc', btoa(binaryStr));
                    } catch (e) {}
                })();
                return updated;
            });
        });

        // 3. Silently trigger God-Tier Ripper in the background
        const mediaListener = StealthBrowser.addListener('onMediaDetected', async (info) => {
            if (!vaultKey) {
                alert("Set your vault key before ripping");
                return;
            }
            const targetLower = (info.url || '').toLowerCase();
            const isYouTube = targetLower.includes('youtube.com') || targetLower.includes('youtu.be');

            if (isYouTube) {
                // YouTube runs through youtubei.js (signed API protocol — cannot be native)
                try {
                    setRipState({ active: true, stage: 'youtube', percent: 0, filename: 'YouTube' });
                    const videoId = targetLower.includes('youtu.be/')
                        ? info.url.split('youtu.be/')[1].split('?')[0]
                        : targetLower.includes('/shorts/')
                            ? info.url.split('/shorts/')[1].split('?')[0]
                            : new URL(info.url).searchParams.get('v');

                    const { Innertube } = await import('youtubei.js/web');
                    const yt = await Innertube.create();
                    const ytInfo = await yt.getInfo(videoId);
                    const baseName = (ytInfo.basic_info.title || `yt_${videoId}`)
                        .replace(/[^a-zA-Z0-9_-]/g, '_')
                        .substring(0, 40);

                    // Google rotates the signed API every ~6 months, breaking
                    // whichever youtubei.js version you happen to have pinned.
                    // Ladder: yt.download() -> chooseFormat + stream -> raw fetch().
                    const streamToUint8 = async (readable) => {
                        const reader = readable.getReader();
                        const chunks = [];
                        let total = 0;
                        while (true) {
                            const { done, value } = await reader.read();
                            if (done) break;
                            chunks.push(value);
                            total += value.length;
                        }
                        const out = new Uint8Array(total);
                        let off = 0;
                        for (const c of chunks) { out.set(c, off); off += c.length; }
                        return out;
                    };

                    let fullBuf = null;
                    let strategyUsed = '';
                    const strategies = [
                        ['yt.download', async () => {
                            const stream = await yt.download(videoId, { type: 'video+audio', quality: 'best', format: 'mp4' });
                            return await streamToUint8(stream);
                        }],
                        ['chooseFormat+download', async () => {
                            const fmt = ytInfo.chooseFormat({ type: 'video+audio', quality: 'best' });
                            if (!fmt) throw new Error('no format');
                            const stream = await fmt.download();
                            return await streamToUint8(stream);
                        }],
                        ['chooseFormat+fetch', async () => {
                            const fmt = ytInfo.chooseFormat({ type: 'video+audio', quality: 'best' });
                            if (!fmt || !fmt.url) throw new Error('no format url');
                            const res = await fetch(fmt.url);
                            if (!res.ok) throw new Error('HTTP ' + res.status);
                            return new Uint8Array(await res.arrayBuffer());
                        }],
                    ];
                    let lastErr = null;
                    for (const [name, fn] of strategies) {
                        try {
                            fullBuf = await fn();
                            strategyUsed = name;
                            break;
                        } catch (e) {
                            console.warn(`YT strategy "${name}" failed:`, e);
                            lastErr = e;
                        }
                    }
                    if (!fullBuf) throw lastErr || new Error('All YouTube strategies failed');
                    console.log('YouTube rip succeeded via:', strategyUsed);

                    const key = await getCryptoKey(vaultKey);
                    const iv = crypto.getRandomValues(new Uint8Array(12));
                    const enc = await crypto.subtle.encrypt({ name: "AES-GCM", iv }, key, fullBuf);

                    const combined = new Uint8Array(12 + enc.byteLength);
                    combined.set(iv, 0);
                    combined.set(new Uint8Array(enc), 12);

                    const filename = `${baseName}_${Date.now()}.mp4`;
                    const b64 = await new Promise((resolve) => {
                        const fr = new FileReader();
                        fr.onloadend = () => resolve(fr.result.split(',')[1]);
                        fr.readAsDataURL(new Blob([combined]));
                    });
                    await Filesystem.mkdir({ path: 'sovereign_media', directory: Directory.Data, recursive: true }).catch(() => {});
                    await Filesystem.writeFile({ path: `sovereign_media/${filename}`, data: b64, directory: Directory.Data });

                    setRipState({ active: true, stage: 'done', percent: 100, filename });
                    // Notify any open RippedMedia view so it refreshes its list.
                    window.dispatchEvent(new Event('sovereign_media_updated'));
                    setTimeout(() => setRipState(s => ({ ...s, active: false })), 3000);
                } catch (e) {
                    console.error("YouTube rip failed:", e);
                    alert("YouTube rip failed:\n\n" + (e.message || 'Unknown'));
                    setRipState({ active: false, stage: '', percent: 0, filename: '' });
                }
            } else {
                // Everything else: native downloader (bypasses CORS, sends session cookies)
                try {
                    await SovereignMediaDownloader.downloadAndEncrypt({
                        url: info.url,
                        referer: info.referer || '',
                        vaultKey,
                        isHls: targetLower.includes('.m3u8')
                    });
                } catch (e) {
                    console.error("Native rip failed:", e);
                    const raw = (e && e.message) ? e.message : String(e);
                    let msg = raw;
                    if (raw.includes('DRM_PROTECTED')) {
                        msg = "This video is DRM-protected (Widevine/PlayReady). The hardware decoder can't be copied — use the Screen Record button in Browser settings below as a workaround.";
                    } else if (raw.includes('HTTP 404') || raw.includes('404')) {
                        msg = "Video URL returned 404 (link expired). Re-open the page and try again.";
                    } else if (raw.includes('HTTP 403')) {
                        msg = "Video URL returned 403 (auth missing). Make sure the video plays once before ripping.";
                    }
                    alert("Rip failed:\n\n" + msg);
                    setRipState({ active: false, stage: '', percent: 0, filename: '' });
                }
            }
        });

        // 4. Progress updates from the native downloader (drives the progress bar)
        const ripProgressListener = SovereignMediaDownloader.addListener('onRipProgress', (e) => {
            setRipState(prev => ({
                active: e.stage !== 'done',
                stage: e.stage,
                percent: e.percent || 0,
                filename: e.filename || prev.filename || ''
            }));
            if (e.stage === 'done') {
                // Broadcast so an open RippedMedia screen refreshes automatically.
                window.dispatchEvent(new Event('sovereign_media_updated'));
                setTimeout(() => setRipState(s => ({ ...s, active: false })), 3000);
            }
        });

        // Capacitor 6 addListener() returns a Promise<PluginListenerHandle>,
        // not a handle directly. The old code checked `if (p.remove)` on a
        // Promise — always false — so listeners stacked up on every settings
        // toggle. Each "Scan & Rip" tap fired the rip 2x, 3x, 4x.
        return () => {
            [syncListener, bookmarkListener, mediaListener, ripProgressListener].forEach(p => {
                if (p && typeof p.then === 'function') {
                    p.then(h => { try { h && h.remove && h.remove(); } catch (e) {} })
                     .catch(() => {});
                } else if (p && typeof p.remove === 'function') {
                    try { p.remove(); } catch (e) {}
                }
            });
        };
    }, [vaultKey, autoNuke, proxyEnabled, proxyHost, proxyPort]);

    return (
        <div className="flex flex-col h-full bg-black text-zinc-300 font-sans">
            {!isUnlocked ? (
                <div className="flex flex-col items-center justify-center h-full p-6 animate-fadeIn">
                    <span className="text-4xl mb-4">🌐</span>
                    <h1 className="text-xl font-semibold text-white mb-6">Unlock browser</h1>
                    <div className="flex items-center gap-2 bg-zinc-950 p-2 rounded-xl border border-cyan-900/50 shadow-inner w-full max-w-sm">
                        <span className="text-lg pl-2">🔑</span>
                        <input type="password" value={vaultKey} onChange={(e) => setVaultKey(e.target.value)} placeholder="Vault key" className="flex-grow bg-transparent text-sm font-mono text-cyan-400 focus:outline-none placeholder:text-zinc-600 px-2" />
                        <button onClick={unlockVault} className="sov-btn sov-btn-sm bg-cyan-900/30 text-cyan-400 border-cyan-900/50">Unlock</button>
                    </div>
                </div>
            ) : (
                <div className="flex flex-col h-full w-full animate-fadeIn p-4 overflow-y-auto">
                    
                    <div className="flex justify-between items-center mb-6 border-b border-zinc-800 pb-4">
                        <h2 className="text-xl font-semibold text-white">Browser</h2>
                        <button onClick={() => onNavigate('home')} className="sov-btn sov-btn-danger sov-btn-sm">Exit</button>
                    </div>

                    {ripState.active && (
                        <div className="bg-indigo-950/50 border border-indigo-700/60 rounded-xl p-3 mb-4 shadow-lg">
                            <div className="flex justify-between items-center mb-2">
                                <span className="text-xs font-mono text-indigo-300 truncate">
                                    {ripState.stage === 'segments' ? '📡 Downloading segments' :
                                     ripState.stage === 'downloading' ? '⬇️ Downloading' :
                                     ripState.stage === 'playlist' ? '📋 Reading playlist' :
                                     ripState.stage === 'youtube' ? '▶️ YouTube extract' :
                                     ripState.stage === 'done' ? '✅ Saved' :
                                     '💾 ' + (ripState.stage || '...')}
                                </span>
                                <span className="text-xs font-mono text-indigo-400">{ripState.percent}%</span>
                            </div>
                            <div className="w-full bg-black rounded-full h-1.5 overflow-hidden">
                                <div className="bg-indigo-500 h-full transition-all duration-200" style={{ width: `${ripState.percent}%` }} />
                            </div>
                            {ripState.filename && (
                                <p className="text-[10px] font-mono text-indigo-500/80 mt-1 truncate">{ripState.filename}</p>
                            )}
                        </div>
                    )}

                    <h3 className="text-sm font-semibold text-zinc-300 mb-3">Tabs</h3>
                    <div className="grid grid-cols-2 gap-3 mb-8">
                        {tabs.map(tab => (
                            <div key={tab.id} className={`bg-zinc-900 border rounded-xl flex flex-col overflow-hidden relative shadow-lg ${tab.id === activeTabId ? 'border-cyan-500 shadow-[0_0_15px_rgba(6,182,212,0.15)]' : 'border-zinc-800'}`}>
                                <div className="bg-black border-b border-zinc-800 px-3 py-2 flex justify-between items-center">
                                    <span className="text-xs font-bold text-zinc-300 truncate pr-2">{tab.title}</span>
                                    <button onClick={(e) => closeTab(tab.id, e)} className="text-zinc-600 hover:text-rose-400 font-bold p-1">✕</button>
                                </div>
                                <div onClick={() => { setActiveTabId(tab.id); handleNavigate(tab.url, tab.id); }} className="h-20 bg-zinc-950 p-3 cursor-pointer flex items-center justify-center">
                                    <span className="text-4xl text-zinc-800 font-black">⧉</span>
                                </div>
                            </div>
                        ))}
                        <button onClick={createNewTab} className="sov-tile items-center justify-center text-center">
                            <span className="text-3xl text-zinc-500">+</span>
                            <span className="sov-tile-label text-xs">New tab</span>
                        </button>
                    </div>

                    <h3 className="text-sm font-semibold text-zinc-300 mb-3">Saved sites</h3>
                    <div className="flex flex-col gap-2 mb-8">
                        {bookmarks.length === 0 ? (
                            <div className="text-center text-xs font-mono text-zinc-600 py-6 bg-zinc-900/30 rounded-xl border border-zinc-800 border-dashed">No secure bookmarks saved.</div>
                        ) : (
                            bookmarks.map((bm, idx) => (
                                <div key={idx} onClick={() => { handleNavigate(bm); }} className="p-4 bg-zinc-900 border border-zinc-800 rounded-xl text-sm font-mono text-cyan-400 truncate cursor-pointer hover:border-cyan-500 active:scale-95 transition-all shadow-md">{bm}</div>
                            ))
                        )}
                    </div>

                    <h3 className="text-sm font-semibold text-zinc-300 mb-3">Settings</h3>
                    <div className="bg-zinc-900 rounded-xl border border-zinc-800 p-4 flex flex-col gap-5">
                        <div className="flex items-center justify-between">
                            <span className="text-sm font-medium text-zinc-300">Clear session on exit</span>
                            <input type="checkbox" checked={autoNuke} onChange={() => setAutoNuke(!autoNuke)} className="w-5 h-5 accent-rose-600" />
                        </div>
                        <div className="flex flex-col gap-3">
                            <div className="flex items-center justify-between">
                                <span className="text-sm font-medium text-zinc-300">SOCKS5 proxy</span>
                                <input type="checkbox" checked={proxyEnabled} onChange={() => setProxyEnabled(!proxyEnabled)} className="w-5 h-5 accent-emerald-500" />
                            </div>
                            {proxyEnabled && (
                                <div className="flex gap-2">
                                    <input type="text" value={proxyHost} onChange={(e) => setProxyHost(e.target.value)} className="w-2/3 bg-black border border-zinc-700 rounded-lg px-3 py-2 text-xs font-mono text-zinc-300" placeholder="Host IP" />
                                    <input type="text" value={proxyPort} onChange={(e) => setProxyPort(e.target.value)} className="w-1/3 bg-black border border-zinc-700 rounded-lg px-3 py-2 text-xs font-mono text-zinc-300" placeholder="Port" />
                                </div>
                            )}
                        </div>
                    </div>

                    {/* SCREEN RECORDER — Widevine workaround */}
                    <div className="bg-zinc-900 rounded-xl border border-zinc-800 p-4 flex flex-col gap-3 mt-4">
                        <div className="flex items-center justify-between">
                            <div className="flex flex-col">
                                <span className="text-sm font-medium text-amber-400">Screen record</span>
                                <span className="text-[11px] text-zinc-500 mt-0.5">
                                    {recording ? 'Recording — tap Stop when done' : 'Workaround for DRM-protected video'}
                                </span>
                            </div>
                        </div>
                        {!recording ? (
                            <button onClick={startScreenRecord} className="sov-btn sov-btn-primary sov-btn-sm w-full">
                                ▶ Start recording
                            </button>
                        ) : (
                            <button onClick={stopScreenRecord} className="sov-btn sov-btn-danger-solid sov-btn-sm w-full">
                                ⏹ Stop and save
                            </button>
                        )}
                        <p className="text-[10px] text-zinc-500 leading-relaxed">
                            Turn off Screenshot Shield first if you get black frames. Tap Start, play the video in fullscreen, then close the browser dialog and come back here to tap Stop.
                        </p>
                    </div>

                    {/* AD BLOCKER */}
                    <div className="bg-zinc-900 rounded-xl border border-zinc-800 p-4 flex flex-col gap-3 mt-4">
                        <div className="flex items-center justify-between">
                            <div className="flex flex-col">
                                <span className="text-sm font-medium text-emerald-400">Ad blocker</span>
                                <span className="text-[11px] text-zinc-500 mt-0.5">
                                    {adBlockEnabled
                                        ? `Blocked ${blockedCount} request${blockedCount === 1 ? '' : 's'}`
                                        : 'Disabled'}
                                </span>
                            </div>
                            <input
                                type="checkbox"
                                checked={adBlockEnabled}
                                onChange={() => setAdBlockEnabled(!adBlockEnabled)}
                                className="w-5 h-5 accent-emerald-500"
                            />
                        </div>
                        {adBlockEnabled && activeHost && (
                            <button
                                onClick={toggleAllowCurrentSite}
                                className="sov-btn sov-btn-secondary sov-btn-sm w-full"
                            >
                                {adBlockAllowHosts.includes(activeHost)
                                    ? `✓ Ads allowed here (${activeHost})`
                                    : `Disable blocking on ${activeHost}`}
                            </button>
                        )}
                        {adBlockAllowHosts.length > 0 && (
                            <div className="flex flex-wrap gap-1.5 pt-1">
                                {adBlockAllowHosts.map(h => (
                                    <button
                                        key={h}
                                        onClick={() => setAdBlockAllowHosts(prev => prev.filter(x => x !== h))}
                                        className="text-[10px] font-mono bg-black border border-zinc-700 text-zinc-400 px-2 py-1 rounded-full active:scale-95"
                                    >
                                        {h} ✕
                                    </button>
                                ))}
                            </div>
                        )}
                    </div>
                </div>
            )}
        </div>
    );
}

export default SovereignBrowser;
