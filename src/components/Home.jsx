import React, { useState, useEffect } from 'react';
import { registerPlugin } from "@capacitor/core";

const ShizukuRunner = registerPlugin('ShizukuRunner');

export function Home({ onNavigate, navigateTo, currentMode = "BASIC" }) {
  const [panic, setPanic] = useState(false);
    const [shizukuStatus, setShizukuStatus] = useState("CHECKING");
    const [meshActive, setMeshActive] = useState(localStorage.getItem("sovereign_mesh_node") === "true");

    // DEFINED BEFORE USE-EFFECT TO PREVENT FATAL REACT CRASH
    const checkEngineStatus = async () => {
        try {
            const res = await ShizukuRunner.checkStatus();
            setShizukuStatus(res.granted ? "CONNECTED" : "OFFLINE");
        } catch (e) {
            setShizukuStatus("OFFLINE");
        }
    };

    useEffect(() => {
        checkEngineStatus();
    }, []);

    const forceConnect = async () => {
        try {
            await ShizukuRunner.forceShizukuLink();
            setTimeout(checkEngineStatus, 1500);
        } catch (e) {
            console.warn("Failed native request.");
        }
    };

    // Route IDs are unchanged — only the labels and blurbs are reworded.
    const allTools = [
        { id: "worldclock", icon: "⏱️", label: "Chronos Hub", desc: "Stopwatch, timer, world clock", isExpert: false },
        { id: "swarm_comms", icon: "🐝", label: "Swarm Comms", desc: "Offline group messaging", isExpert: false },
        { id: "calendar", icon: "📅", label: "Calendar", desc: "Scheduling and alarms", isExpert: false },
        { id: "recorder", icon: "🎙️", label: "Stealth Recorder", desc: "Encrypted voice notes", isExpert: false },
        { id: "netsec", icon: "⚡", label: "NetSec & SysOps", desc: "Network and system diagnostics", isExpert: true },
        { id: "debloat", icon: "☣️", label: "Target Eradication", desc: "Remove bloatware and hidden apps", isExpert: true },
        { id: "shred", icon: "☢️", label: "Data Shredder", desc: "Permanently erase files", isExpert: true },
        { id: "fileviewer", icon: "📁", label: "File Explorer", desc: "Browse device storage", isExpert: true },
        { id: "audio", icon: "🎧", label: "Sovereign Audio", desc: "Background music player", isExpert: false },
        { id: "gallery", icon: "🖼️", label: "Secure Gallery", desc: "Encrypted photos and video", isExpert: false },
        { id: "qr_gen", icon: "🔳", label: "QR & Barcodes", desc: "Generate and scan codes", isExpert: false },
        { id: "comms", icon: "📡", label: "Comm Link", desc: "Peer-to-peer chat", isExpert: false },
        { id: "aes", icon: "🔐", label: "AES Cipher", desc: "Text encryption and keys", isExpert: false },
        { id: "datautils", icon: "🧰", label: "Data Utilities", desc: "Hashing and encoding", isExpert: false },
        { id: "browser", icon: "🌐", label: "Stealth Browser", desc: "Private browsing sessions", isExpert: false },
        { id: "camera", icon: "📸", label: "Sovereign Camera", desc: "Photos, video, QR, OCR", isExpert: false },
        { id: "docs", icon: "📝", label: "Encrypted Docs", desc: "Notes and documents", isExpert: false },
        { id: "vault", icon: "🏦", label: "Secure Vault", desc: "Passwords and credentials", isExpert: false },
        { id: "ai", icon: "🧠", label: "Smart AI", desc: "On-device assistant", isExpert: false },
        { id: "calc", icon: "🧮", label: "Stealth Calc", desc: "Standard, timesheet, tax", isExpert: false },
        { id: "ripped_media", icon: "🗄️", label: "Ripped Media", desc: "Saved downloads", isExpert: false }
];

    
  if (panic) {
    return (
      <div style={{background:'black', color:'#00ff00', height:'100vh', padding:'10px', fontFamily:'monospace', fontSize:'11px', zIndex:9999, position:'fixed', top:0, left:0, width:'100%', overflow:'hidden'}}>
        Kernel panic - not syncing: VFS: Unable to mount root fs on unknown-block(0,0)<br/>
        CPU: 0 PID: 1 Comm: init Not tainted Sovereign-OS<br/>
        Hardware name: Secure Enclave<br/>
        Call Trace:<br/>
         dump_stack+0x5c/0x7c<br/>
         panic+0x101/0x2c3<br/>
         sys_mount+0x289/0x2e0<br/>
        ---[ end Kernel panic - not syncing: Fatal exception ]---<br/><br/>
        [!] SEGMENTATION FAULT IN ENCRYPTED MODULE.<br/>
        [!] ATTEMPTING MEMORY DUMP... FAILED.<br/>
        [!] CRITICAL I/O ERROR ON SECURE VOLUME.<br/>
        [!] SYSTEM HALTED.
      </div>
    );
  }

  return (
    <div className="p-6 pb-24 space-y-6 max-w-xl mx-auto select-none animate-fade-in">
            
            {/* Mesh opt-in banner */}
            {!meshActive && (
                <div className="mb-6 border border-orange-500/40 bg-orange-950/30 p-4 rounded-2xl shadow-lg shrink-0">
                    <h3 className="text-sm font-semibold text-orange-300 mb-2 flex items-center gap-2">
                        <span>📡</span> Join the local mesh
                    </h3>
                    <p className="text-xs text-orange-200/70 mb-3 leading-relaxed">
                        Let this device relay encrypted messages to nearby peers over Bluetooth, with no internet connection needed.
                    </p>
                    <p className="text-[11px] text-orange-300/70 mb-4 leading-relaxed">
                        This is a one-time opt-in and can't be undone from inside the app.
                    </p>
                    <button
                        onClick={() => { localStorage.setItem("sovereign_mesh_node", "true"); setMeshActive(true); }}
                        className="sov-btn sov-btn-block sov-btn-lg bg-orange-900/40 border-orange-500/50 text-orange-300">
                        Turn on mesh
                    </button>
                </div>
            )}
            
            {meshActive && (
                <div className="mb-6 w-full flex items-center justify-between gap-3 border border-emerald-900/50 bg-emerald-950/20 p-3 rounded-2xl shrink-0">
                    <div className="flex items-center gap-3 min-w-0">
                        <span className="relative flex h-3 w-3 shrink-0">
                            <span className="animate-ping absolute inline-flex h-full w-full rounded-full bg-emerald-400 opacity-75"></span>
                            <span className="relative inline-flex rounded-full h-3 w-3 bg-emerald-500"></span>
                        </span>
                        <div className="min-w-0">
                            <h3 className="text-sm font-semibold text-emerald-300 truncate">Mesh is on</h3>
                            <p className="text-[11px] text-emerald-500/80 truncate">Relaying to nearby peers</p>
                        </div>
                    </div>
                    <span className="text-[10px] text-emerald-200 font-semibold px-2.5 py-1 bg-emerald-500/20 border border-emerald-500/40 rounded-full shrink-0">
                        Active
                    </span>
                </div>
            )}

            {/* Shizuku banner — Expert mode only */}
            {currentMode === "EXPERT" && (
                <div className={`w-full p-4 rounded-2xl flex justify-between items-center gap-3 shadow-xl mb-6 border ${shizukuStatus === 'CONNECTED' ? 'bg-emerald-950/30 border-emerald-900/50' : 'bg-red-950/30 border-red-900/50'}`}>
                    <div className="min-w-0">
                        <h3 className="text-sm font-semibold text-white flex items-center gap-2">
                            <span>⚙️</span> Shizuku
                        </h3>
                        <p className="text-[11px] text-zinc-400 mt-0.5 truncate">
                            {shizukuStatus === 'CONNECTED'
                                ? "Connected — root tools available"
                                : "Not connected — root tools unavailable"}
                        </p>
                    </div>
                    {shizukuStatus === 'CONNECTED' ? (
                        <span className="sov-btn sov-btn-sm bg-emerald-900 border-emerald-700 text-emerald-300 shrink-0">Connected</span>
                    ) : (
                        <button onClick={forceConnect} className="sov-btn sov-btn-danger-solid sov-btn-sm shrink-0">Connect</button>
                    )}
                </div>
            )}

            {/* Application Grid */}
            <div className="grid grid-cols-2 gap-3">
                {allTools.map(tool => {
                    // ABORT RENDERING EXPERT TOOLS IN BASIC MODE
                    if (currentMode === "BASIC" && tool.isExpert) return null;
            
                    
                    return (
                        <button 
                            key={tool.id} 
                            onClick={() => { const nav = onNavigate || navigateTo; if(nav) nav(tool.id); }} 
                            className="sov-tile group">
                            
                            {tool.isExpert && (
                                <span className="absolute top-2 right-2 text-[9px] font-semibold uppercase tracking-wide text-red-300 bg-red-500/15 border border-red-500/30 px-1.5 py-0.5 rounded-full">
                                    Root
                                </span>
                            )}
                            
                            <div className="relative z-10 flex flex-col h-full w-full pointer-events-none">
                                <span className="sov-tile-icon">{tool.icon}</span>
                                <span className="sov-tile-label group-hover:text-[var(--accent-text)] transition-colors">{tool.label}</span>
                                <span className="sov-tile-desc">{tool.desc}</span>
                            </div>
                        </button>
                    );
                })}
            </div>
        </div>
    );
}
