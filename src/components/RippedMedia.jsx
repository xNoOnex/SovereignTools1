import React, { useState, useEffect, useCallback } from 'react';
import { Filesystem, Directory } from '@capacitor/filesystem';
import { registerPlugin } from '@capacitor/core';

const SovereignMediaDownloader = registerPlugin('SovereignMediaDownloader');

// Returns { mime, kind } where kind is one of: video / audio / image / unknown.
// The kind drives which media element gets rendered — critical because .dat
// files can't be played as audio, and .ts segments are not universally decodable.
const detectMediaType = (filename) => {
    const ext = (filename.split('.').pop() || '').toLowerCase();
    const videoExts = ['mp4', 'webm', 'mkv', 'mov', 'ts', 'm4v'];
    const audioExts = ['mp3', 'm4a', 'ogg', 'wav', 'aac', 'flac'];
    const imageExts = ['jpg', 'jpeg', 'png', 'gif', 'webp'];

    if (videoExts.includes(ext)) {
        if (ext === 'ts') return { mime: 'video/mp2t', kind: 'video' };
        if (ext === 'mkv') return { mime: 'video/x-matroska', kind: 'video' };
        if (ext === 'mov') return { mime: 'video/quicktime', kind: 'video' };
        return { mime: 'video/' + ext, kind: 'video' };
    }
    if (audioExts.includes(ext)) {
        if (ext === 'mp3') return { mime: 'audio/mpeg', kind: 'audio' };
        if (ext === 'm4a') return { mime: 'audio/mp4', kind: 'audio' };
        if (ext === 'ogg') return { mime: 'audio/ogg', kind: 'audio' };
        if (ext === 'wav') return { mime: 'audio/wav', kind: 'audio' };
        return { mime: 'audio/' + ext, kind: 'audio' };
    }
    if (imageExts.includes(ext)) {
        return { mime: 'image/' + (ext === 'jpg' ? 'jpeg' : ext), kind: 'image' };
    }
    return { mime: 'application/octet-stream', kind: 'unknown' };
};

const formatSize = (bytes) => {
    if (bytes == null || bytes === 0) return '';
    if (bytes < 1024) return bytes + ' B';
    if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
    if (bytes < 1024 * 1024 * 1024) return (bytes / (1024 * 1024)).toFixed(1) + ' MB';
    return (bytes / (1024 * 1024 * 1024)).toFixed(2) + ' GB';
};

export function RippedMedia({ onNavigate }) {
    const [vaultKey, setVaultKey] = useState('');
    const [mediaFiles, setMediaFiles] = useState([]);
    const [fileSizes, setFileSizes] = useState({});
    const [activeMedia, setActiveMedia] = useState(null);
    // Per-file UI state: 'decrypting' or 'error:<reason>'
    const [perFileState, setPerFileState] = useState({});
    const [loading, setLoading] = useState(false);
    const [globalError, setGlobalError] = useState('');

    const loadMedia = useCallback(async () => {
        setLoading(true);
        setGlobalError('');
        try {
            const res = await Filesystem.readdir({
                path: 'sovereign_media',
                directory: Directory.Data
            });
            const files = (res.files || []).filter(f => !f.name.startsWith('.'));

            // Files are named with timestamp suffixes; sort newest-first.
            files.sort((a, b) => {
                const a1 = (a.name || '').toLowerCase();
                const b1 = (b.name || '').toLowerCase();
                return b1.localeCompare(a1);
            });

            setMediaFiles(files);

            // Try f.size (returned by readdir in Capacitor v6); fall back to
            // stat() for any entry missing a size field.
            const sizes = {};
            const needStat = [];
            files.forEach(f => {
                if (typeof f.size === 'number' && f.size >= 0) {
                    sizes[f.name] = f.size;
                } else {
                    needStat.push(f);
                }
            });

            await Promise.all(needStat.map(async f => {
                try {
                    const st = await Filesystem.stat({
                        path: `sovereign_media/${f.name}`,
                        directory: Directory.Data
                    });
                    if (typeof st.size === 'number') sizes[f.name] = st.size;
                } catch (e) { /* size stays unset */ }
            }));
            setFileSizes(sizes);
        } catch (e) {
            // Directory doesn't exist yet — not an error, just an empty vault.
            setMediaFiles([]);
            setFileSizes({});
        } finally {
            setLoading(false);
        }
    }, []);

    useEffect(() => { loadMedia(); }, [loadMedia]);

    // Auto-refresh when the browser finishes a rip and dispatches this event.
    useEffect(() => {
        const handler = () => loadMedia();
        window.addEventListener('sovereign_media_updated', handler);
        return () => window.removeEventListener('sovereign_media_updated', handler);
    }, [loadMedia]);

    // Revoke blob URL on unmount so we don't leak object URLs across sessions.
    useEffect(() => {
        return () => {
            if (activeMedia) {
                try { URL.revokeObjectURL(activeMedia.url); } catch (e) {}
            }
        };
    }, [activeMedia]);

    const getCryptoKey = async (password) => {
        const enc = new TextEncoder();
        const keyMaterial = await crypto.subtle.importKey(
            "raw", enc.encode(password), { name: "PBKDF2" }, false, ["deriveKey"]
        );
        return await crypto.subtle.deriveKey(
            { name: "PBKDF2", salt: enc.encode("sovereign_salt_99"), iterations: 100000, hash: "SHA-256" },
            keyMaterial, { name: "AES-GCM", length: 256 }, false, ["decrypt"]
        );
    };

    const unlockMedia = async (file) => {
        if (!vaultKey) {
            setGlobalError("Enter your vault key first.");
            return;
        }
        setGlobalError('');
        setPerFileState(prev => ({ ...prev, [file.name]: 'decrypting' }));

        try {
            const fileData = await Filesystem.readFile({
                path: `sovereign_media/${file.name}`,
                directory: Directory.Data
            });

            // Base64 → Uint8Array (chunked to avoid OOM on large files).
            const binaryString = atob(fileData.data);
            const combined = new Uint8Array(binaryString.length);
            for (let i = 0; i < binaryString.length; i++) {
                combined[i] = binaryString.charCodeAt(i);
            }

            if (combined.length <= 12) {
                throw new Error("FILE_TOO_SMALL");
            }

            const iv = combined.slice(0, 12);
            const ciphertext = combined.slice(12);

            const key = await getCryptoKey(vaultKey);
            const decryptedBuffer = await crypto.subtle.decrypt(
                { name: "AES-GCM", iv }, key, ciphertext
            );

            const { mime, kind } = detectMediaType(file.name);
            const blob = new Blob([decryptedBuffer], { type: mime });
            const url = URL.createObjectURL(blob);

            // Clear the per-file state on success.
            setPerFileState(prev => {
                const copy = { ...prev };
                delete copy[file.name];
                return copy;
            });

            // Swap out the previous media URL if any.
            if (activeMedia && activeMedia.url) {
                try { URL.revokeObjectURL(activeMedia.url); } catch (e) {}
            }

            setActiveMedia({ name: file.name, url, type: mime, kind });
        } catch (e) {
            console.error("Decrypt failed:", e);
            let msg = "Wrong vault key";
            if (e.message && e.message.includes("FILE_TOO_SMALL")) {
                msg = "File corrupted (too small)";
            } else if (e.name === 'OperationError') {
                msg = "Wrong vault key";
            } else if (e.message && e.message.includes("not found")) {
                msg = "File missing";
            }
            setPerFileState(prev => ({ ...prev, [file.name]: 'error:' + msg }));
        }
    };

    const remuxFile = async (file) => {
        if (!vaultKey) {
            setGlobalError("Enter your vault key first.");
            return;
        }
        setGlobalError('');
        setPerFileState(prev => ({ ...prev, [file.name]: 'remuxing' }));
        try {
            await SovereignMediaDownloader.remuxVaultFile({
                filename: file.name,
                vaultKey
            });
            setPerFileState(prev => {
                const copy = { ...prev };
                delete copy[file.name];
                return copy;
            });
            await loadMedia();
            window.dispatchEvent(new Event('sovereign_media_updated'));
        } catch (e) {
            const raw = (e && e.message) ? e.message : String(e);
            setPerFileState(prev => ({ ...prev, [file.name]: 'error:' + raw }));
        }
    };

    const deleteFile = async (file) => {
        if (!window.confirm(`Delete "${file.name}"?`)) return;
        try {
            await Filesystem.deleteFile({
                path: `sovereign_media/${file.name}`,
                directory: Directory.Data
            });
            if (activeMedia && activeMedia.name === file.name) {
                try { URL.revokeObjectURL(activeMedia.url); } catch (e) {}
                setActiveMedia(null);
            }
            await loadMedia();
        } catch (e) {
            setGlobalError("Delete failed: " + (e.message || 'unknown'));
        }
    };

    const closeMedia = () => {
        if (activeMedia && activeMedia.url) {
            try { URL.revokeObjectURL(activeMedia.url); } catch (e) {}
        }
        setActiveMedia(null);
    };

    return (
        <div className="flex flex-col h-screen bg-black text-white p-4 pb-20">
            <div className="flex justify-between items-center border-b border-indigo-900/50 pb-4 mb-4 gap-2">
                <div>
                    <h2 className="text-xl font-semibold text-indigo-400">Ripped Media</h2>
                    <p className="text-[10px] text-zinc-500 font-mono">
                        {mediaFiles.length} file{mediaFiles.length === 1 ? '' : 's'} in vault
                    </p>
                </div>
                <div className="flex gap-2">
                    <button
                        onClick={loadMedia}
                        disabled={loading}
                        className="bg-zinc-900 px-4 py-2 rounded-full text-xs font-semibold border border-zinc-700 disabled:opacity-50 active:scale-95 transition-transform"
                    >
                        {loading ? 'Loading…' : 'Refresh'}
                    </button>
                    <button
                        onClick={() => onNavigate('home')}
                        className="bg-zinc-900 px-4 py-2 rounded-full text-xs font-semibold border border-zinc-700 active:scale-95 transition-transform"
                    >
                        Exit
                    </button>
                </div>
            </div>

            <input
                type="password"
                value={vaultKey}
                onChange={(e) => { setVaultKey(e.target.value); setGlobalError(''); }}
                placeholder="Enter Session Vault Key..."
                autoComplete="off"
                className="w-full bg-zinc-950 border border-zinc-800 rounded-xl p-3 text-sm text-zinc-300 focus:outline-none focus:border-indigo-500 mb-3"
            />

            {globalError && (
                <div className="bg-red-950/50 border border-red-800 text-red-300 text-xs font-mono p-2 rounded-lg mb-3">
                    {globalError}
                </div>
            )}

            {activeMedia && (
                <div className="mb-4 p-2 border border-indigo-900/50 rounded-2xl bg-zinc-950">
                    <div className="flex justify-between items-center mb-2 px-1 gap-2">
                        <span className="text-xs font-mono text-indigo-300 truncate">{activeMedia.name}</span>
                        <span className="text-[10px] font-mono text-zinc-500 shrink-0">{activeMedia.kind}</span>
                    </div>
                    {activeMedia.kind === 'video' && activeMedia.name.toLowerCase().endsWith('.ts') && (
                        <p className="text-[10px] text-amber-400 font-mono px-2 mb-1 leading-relaxed">
                            ⚠️ .ts is fragmented MPEG-TS — some players can't decode it without remuxing to .mp4.
                        </p>
                    )}
                    {activeMedia.kind === 'video' && (
                        <video
                            src={activeMedia.url}
                            controls
                            autoPlay
                            playsInline
                            className="w-full rounded-xl bg-black"
                        />
                    )}
                    {activeMedia.kind === 'image' && (
                        <img
                            src={activeMedia.url}
                            alt={activeMedia.name}
                            className="w-full rounded-xl max-h-96 object-contain bg-black"
                        />
                    )}
                    {activeMedia.kind === 'audio' && (
                        <audio src={activeMedia.url} controls autoPlay className="w-full" />
                    )}
                    {activeMedia.kind === 'unknown' && (
                        <div className="p-4 text-center text-xs text-zinc-500 font-mono">
                            Unknown format — no player available in-app.
                        </div>
                    )}
                    <button
                        onClick={closeMedia}
                        className="w-full mt-2 py-2 bg-indigo-900/30 text-indigo-400 font-semibold text-xs rounded-full active:scale-95 transition-transform"
                    >
                        Close
                    </button>
                </div>
            )}

            <div className="flex-1 overflow-y-auto space-y-2">
                {mediaFiles.length === 0 && !loading ? (
                    <div className="text-center text-zinc-500 text-xs mt-10 px-4">
                        <p className="mb-2">Nothing saved yet.</p>
                        <p className="text-[10px] text-zinc-600 font-mono leading-relaxed">
                            Rip media from the Stealth Browser with <span className="text-indigo-400">⋮ → Scan &amp; Rip Media</span>.
                        </p>
                    </div>
                ) : (
                    mediaFiles.map((file) => {
                        const state = perFileState[file.name];
                        const isDecrypting = state === 'decrypting';
                        const isRemuxing = state === 'remuxing';
                        const error = (state && state.startsWith('error:')) ? state.slice(6) : null;
                        const size = fileSizes[file.name];
                        const ext = (file.name.split('.').pop() || '?').toLowerCase();
                        return (
                            <div
                                key={file.name}
                                className="flex flex-col gap-1.5 p-3 bg-zinc-950 border border-zinc-800 rounded-xl"
                            >
                                <div className="flex justify-between items-center gap-2">
                                    <div className="min-w-0 flex-1">
                                        <div className="text-xs font-mono text-zinc-300 truncate">
                                            {file.name}
                                        </div>
                                        <div className="text-[10px] font-mono text-zinc-500">
                                            {size != null ? formatSize(size) : '—'}
                                            {' · '}
                                            {ext}
                                        </div>
                                    </div>
                                    <div className="flex gap-1.5 shrink-0">
                                        {ext === 'ts' && (
                                            <button
                                                onClick={() => remuxFile(file)}
                                                disabled={isRemuxing || !vaultKey}
                                                className="bg-emerald-900/50 text-emerald-300 font-bold px-2 py-2 rounded-lg text-[10px] tracking-wider active:scale-95 transition-all disabled:opacity-40"
                                                title="Remux .ts to .mp4 for universal playback"
                                            >
                                                {isRemuxing ? '…' : '→ MP4'}
                                            </button>
                                        )}
                                        <button
                                            onClick={() => unlockMedia(file)}
                                            disabled={isDecrypting || !vaultKey}
                                            className="bg-indigo-900/50 text-indigo-300 font-bold px-3 py-2 rounded-lg text-[10px] tracking-wider active:scale-95 transition-all disabled:opacity-40"
                                        >
                                            {isDecrypting ? '…' : 'DECRYPT'}
                                        </button>
                                        <button
                                            onClick={() => deleteFile(file)}
                                            className="bg-red-950/50 text-red-400 border border-red-900/50 font-bold px-2 py-2 rounded-lg text-[10px] active:scale-95 transition-transform"
                                            aria-label={`Delete ${file.name}`}
                                        >
                                            ✕
                                        </button>
                                    </div>
                                </div>
                                {error && (
                                    <div className="text-[10px] font-mono text-red-400 bg-red-950/30 px-2 py-1 rounded border border-red-900/30">
                                        {error}
                                    </div>
                                )}
                            </div>
                        );
                    })
                )}
            </div>
        </div>
    );
}

export default RippedMedia;