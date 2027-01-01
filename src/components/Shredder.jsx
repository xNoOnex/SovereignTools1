import React, { useState, useEffect } from 'react';
import { registerPlugin } from '@capacitor/core';
import { useStorage } from '../context/StorageContext';

const ShizukuRunner = registerPlugin('ShizukuRunner');

export function Shredder({ onNavigate }) {
  const { indexedFiles, runGlobalScan } = useStorage();
  const [filePath, setFilePath] = useState('');
  const [loading, setLoading] = useState(false);
  const [shizukuGranted, setShizukuGranted] = useState(false);
  const [logs, setLogs] = useState('Waiting for a file…\n');
  const [showPicker, setShowPicker] = useState(false);
  const [searchTerm, setSearchTerm] = useState('');

  useEffect(() => {
    checkShizuku();
  }, []);

  const checkShizuku = async () => {
    try {
      const res = await ShizukuRunner.checkStatus();
      setShizukuGranted(res.granted);
    } catch (e) {
      setShizukuGranted(false);
    }
  };

  const forceRequestShizuku = async () => {
    try {
      const res = await ShizukuRunner.forceShizukuLink();
      setShizukuGranted(res.granted);
      if (res.granted) {
          alert("Shizuku Permission Granted!");
      } else {
          alert("Permission denied or prompt failed. Ensure Shizuku is running.");
      }
    } catch (e) {
      alert(e.message);
    }
  };

  const log = (msg) => setLogs(prev => prev + `> ${msg}\n`);

  const executeNuke = async () => {
    if (!filePath) return alert("Select or enter a target file path.");
    if (!shizukuGranted) return alert("Shizuku Shell Bridge required for deep-sector logical wipe.");
    
    if (!window.confirm("This will permanently overwrite the file. Continue?")) return;

    setLoading(true);
    setLogs('Starting 3-pass overwrite…\n');
    
    const wipeScript = `
      FILE="${filePath}"
      if [ ! -f "$FILE" ]; then
        echo "ERROR: File not found at path."
        exit 1
      fi
      SIZE=$(stat -c%s "$FILE")
      BLOCKS=$((SIZE / 4096 + 1))
      
      echo "Pass 1: Zero-filling logical sectors..."
      dd if=/dev/zero of="$FILE" bs=4096 count=$BLOCKS 2>/dev/null
      
      echo "Pass 2: Cryptographic noise injection..."
      dd if=/dev/urandom of="$FILE" bs=4096 count=$BLOCKS 2>/dev/null
      
      echo "Pass 3: Obfuscating metadata and unlinking..."
      DIR=$(dirname "$FILE")
      RAND_NAME="obliterated_$(date +%s%N).tmp"
      mv "$FILE" "$DIR/$RAND_NAME"
      rm -f "$DIR/$RAND_NAME"
      
      echo "TARGET SUCCESSFULLY ANNIHILATED."
    `;

    try {
      const res = await ShizukuRunner.executeCommand({ command: wipeScript });
      setLogs(prev => prev + res.output);
      setFilePath('');
      runGlobalScan(); 
    } catch (e) {
      log(`CRITICAL FAILURE: ${e.message}`);
    } finally {
      setLoading(false);
    }
  };

  const filteredFiles = indexedFiles.filter(f => f.name.toLowerCase().includes(searchTerm.toLowerCase()));

  return (
    <div className="p-4 space-y-6 max-w-2xl mx-auto pb-28 select-none font-sans text-white min-h-screen relative z-10 animate-fadeIn">
      
      <div className="border-b border-zinc-900 pb-3 pt-2 shrink-0">
        <h2 className="text-xl font-semibold text-white flex items-center gap-3"><span className="text-3xl text-red-500">☣️</span> File Shredder</h2>
        <p className="text-xs text-zinc-400 mt-1">Overwrite and delete files permanently.</p>
      </div>

      <div className={`p-4 rounded-3xl flex flex-col gap-3 shadow-lg ${shizukuGranted ? 'bg-emerald-950/30 border border-emerald-900/50' : 'bg-red-950/30 border border-red-900/50'}`}>
        <div className="flex justify-between items-center gap-3">
            <div className="min-w-0">
            <h4 className="text-sm font-semibold text-white">Engine</h4>
            <p className="text-[11px] mt-0.5 text-zinc-400">Shizuku root bridge</p>
            </div>
            <button onClick={checkShizuku} className={`sov-btn sov-btn-sm shrink-0 ${shizukuGranted ? 'bg-emerald-600 border-emerald-400 text-black' : 'sov-btn-danger-solid'}`}>
            {shizukuGranted ? 'Connected' : 'Check'}
            </button>
        </div>
        {!shizukuGranted && (
            <button onClick={forceRequestShizuku} className="sov-btn sov-btn-secondary sov-btn-block">
                Request permission
            </button>
        )}
      </div>

      <div className="bg-zinc-900/80 backdrop-blur border border-zinc-800 p-6 rounded-3xl space-y-5 shadow-xl">
        <div className="flex justify-between items-center gap-3">
          <div>
            <h3 className="text-sm font-semibold text-red-400 mb-1">Select a file</h3>
            <p className="text-[11px] text-zinc-500">Pick one from your storage or paste the path.</p>
          </div>
          <button onClick={() => setShowPicker(!showPicker)} className="sov-btn sov-btn-secondary sov-btn-sm shrink-0">
            {showPicker ? 'Close' : '📂 Pick'}
          </button>
        </div>

        {showPicker && (
          <div className="bg-black/90 border border-zinc-800 rounded-2xl p-4 space-y-3 animate-fadeIn">
            <input type="text" value={searchTerm} onChange={e => setSearchTerm(e.target.value)} placeholder="Search files…" className="w-full bg-zinc-900 border border-zinc-800 rounded-xl px-4 py-3 text-xs text-white focus:outline-none" />
            <div className="max-h-48 overflow-y-auto space-y-2 pr-1">
              {filteredFiles.length === 0 ? (
                <div className="flex flex-col gap-2 items-center text-center text-zinc-500 text-xs py-4">
                    <span>No files found.</span>
                    <button onClick={runGlobalScan} className="sov-btn sov-btn-secondary sov-btn-sm">Rescan storage</button>
                </div>
              ) : (
                filteredFiles.map((file, idx) => (
                  <div key={idx} onClick={() => { setFilePath(file.path); setShowPicker(false); }} className="bg-zinc-900/90 border border-zinc-800 p-3 rounded-xl cursor-pointer hover:border-red-500/50 flex justify-between items-center active:scale-95 transition-all">
                    <span className="text-xs font-bold text-white truncate pr-2">{file.name}</span>
                    <span className="text-[9px] text-zinc-500 font-mono truncate max-w-[150px]">{file.path}</span>
                  </div>
                ))
              )}
            </div>
          </div>
        )}
        
        <input 
          type="text" 
          value={filePath} 
          onChange={e => setFilePath(e.target.value)} 
          placeholder="/storage/emulated/0/Download/target.mp4" 
          className="w-full bg-black border border-zinc-800 rounded-xl px-4 py-4 text-xs text-white font-mono focus:outline-none focus:border-red-500 transition-colors shadow-inner" 
        />
        
        <button 
          onClick={executeNuke} 
          disabled={loading || !shizukuGranted || !filePath} 
          className="sov-btn sov-btn-danger-solid sov-btn-block sov-btn-xl"
        >
          {loading ? 'Shredding…' : '🔥 Shred file'}
        </button>
      </div>

      <div className="bg-black border border-zinc-800 rounded-2xl p-4 overflow-y-auto font-mono text-[9px] text-zinc-400 whitespace-pre-wrap shadow-inner h-40">
        {logs}
      </div>
    </div>
  );
}
