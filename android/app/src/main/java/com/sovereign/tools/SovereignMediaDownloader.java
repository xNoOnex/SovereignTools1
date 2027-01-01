package com.sovereign.tools;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.webkit.CookieManager;

import androidx.media3.common.MediaItem;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.Transformer;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.CipherOutputStream;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

@CapacitorPlugin(name = "SovereignMediaDownloader")
public class SovereignMediaDownloader extends Plugin {

    private static final String MOBILE_CHROME_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/120.0.6099.144 Mobile Safari/537.36";

    // Key derivation params must match the WebCrypto path used by the YouTube
    // branch in SovereignBrowser.jsx and by RippedMedia.jsx's decrypt.
    private static final String SALT = "sovereign_salt_99";
    private static final int PBKDF2_ITERATIONS = 100000;
    private static final int AES_KEY_BITS = 256;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    /**
     * Per-segment key state, mutated as we walk the playlist. The HLS spec says
     * each #EXT-X-KEY applies to every subsequent segment until another one
     * supersedes it — so we track the current key and stamp every segment with
     * a reference to it. METHOD=NONE turns encryption back off.
     */
    private static final class HlsKey {
        boolean enabled = false;
        boolean isAes128 = false;
        boolean isSampleAes = false;
        String url = null;
        byte[] iv = null;
    }

    private static final class HlsSegment {
        String url;
        HlsKey key;
        String initUrl; // from EXT-X-MAP, may be null for TS streams
    }

    // ---------- Plugin lifecycle ----------

    private void ensureCookieManager() {
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
        } catch (Exception ignored) {}
    }

    private void notifyProgress(String url, String stage, long done, long total, String filename) {
        JSObject ret = new JSObject();
        ret.put("url", url);
        ret.put("stage", stage);
        ret.put("bytesDone", done);
        ret.put("bytesTotal", total);
        ret.put("filename", filename != null ? filename : "");
        if (total > 0) {
            int pct = (int) ((done * 100L) / total);
            if (pct > 100) pct = 100;
            if (pct < 0) pct = 0;
            ret.put("percent", pct);
        } else {
            ret.put("percent", 0);
        }
        if (getActivity() != null) {
            getActivity().runOnUiThread(() -> notifyListeners("onRipProgress", ret));
        } else {
            notifyListeners("onRipProgress", ret);
        }
    }

    // ---------- Generic native fetch (bypasses CORS) ----------

    @PluginMethod
    public void fetch(PluginCall call) {
        final String url = call.getString("url");
        final String method = call.getString("method", "GET");
        final String bodyString = call.getString("body", null);
        final JSONObject headersObj = call.getObject("headers", null);

        if (url == null || url.isEmpty()) {
            call.reject("url is required");
            return;
        }

        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                ensureCookieManager();
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setRequestMethod(method == null ? "GET" : method);
                conn.setConnectTimeout(20000);
                conn.setReadTimeout(60000);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("User-Agent", MOBILE_CHROME_UA);
                conn.setRequestProperty("Accept", "*/*");
                applyHeaders(conn, url, null, headersObj);

                if (bodyString != null &&
                    (method.equalsIgnoreCase("POST") || method.equalsIgnoreCase("PUT"))) {
                    conn.setDoOutput(true);
                    try (OutputStream out = conn.getOutputStream()) {
                        out.write(bodyString.getBytes(StandardCharsets.UTF_8));
                    }
                }

                int status = conn.getResponseCode();
                String contentType = conn.getContentType();
                InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
                if (in == null) in = conn.getInputStream();

                byte[] bodyBytes = readAll(in);

                JSObject ret = new JSObject();
                ret.put("status", status);
                ret.put("contentType", contentType != null ? contentType : "");
                ret.put("bodyBase64", Base64.encodeToString(bodyBytes, Base64.NO_WRAP));
                call.resolve(ret);
            } catch (Exception e) {
                call.reject("fetch failed: " + e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }

    // ---------- Download + STREAMING AES-256-GCM encrypt into sovereign_media ----------
    //
    // Output format matches the JS WebCrypto convention used everywhere else in
    // the app: [IV:12][ciphertext][GCM-tag:16]. RippedMedia.jsx decrypts using
    // iv = combined.slice(0,12); ct = combined.slice(12).

    @PluginMethod
    public void downloadAndEncrypt(PluginCall call) {
        final String url = call.getString("url");
        final String referer = call.getString("referer", "");
        final String vaultKey = call.getString("vaultKey");
        final String filenameArg = call.getString("filename", null);
        final Boolean isHlsFlag = call.getBoolean("isHls", null);
        final JSONObject headersObj = call.getObject("headers", null);

        if (url == null || url.isEmpty()) {
            call.reject("url is required");
            return;
        }
        if (vaultKey == null || vaultKey.isEmpty()) {
            call.reject("vaultKey is required");
            return;
        }

        final boolean isHls =
            (isHlsFlag != null && isHlsFlag) || url.toLowerCase().contains(".m3u8");

        new Thread(() -> {
            File cleanupOnError = null;
            try {
                ensureCookieManager();

                byte[] keyBytes = pbkdf2HmacSha256(
                    vaultKey.getBytes(StandardCharsets.UTF_8),
                    SALT.getBytes(StandardCharsets.UTF_8),
                    PBKDF2_ITERATIONS,
                    AES_KEY_BITS / 8);
                SecretKeySpec aesKey = new SecretKeySpec(keyBytes, "AES");

                byte[] iv = new byte[IV_BYTES];
                new SecureRandom().nextBytes(iv);

                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, aesKey, new GCMParameterSpec(TAG_BITS, iv));

                File mediaDir = new File(getContext().getFilesDir(), "sovereign_media");
                if (!mediaDir.exists()) mediaDir.mkdirs();

                String finalName = null;
                File finalFile = null;

                if (isHls) {
                    // HLS: download to temp -> transmux (MP4) -> encrypt into vault.
                    File tempDir = getContext().getCacheDir();
                    File rawFile = null;
                    File mp4File = null;
                    try {
                        rawFile = streamHlsToTempFile(url, referer, headersObj, tempDir,
                            filenameArg != null && !filenameArg.isEmpty()
                                ? filenameArg : ("hls_" + System.currentTimeMillis()));

                        notifyProgress(url, "remuxing", 99, 100,
                            filenameArg != null ? filenameArg : "");
                        try {
                            mp4File = transmuxToMp4(rawFile, tempDir);
                        } catch (Exception e) {
                            // Transmux is best-effort. If it fails we keep the raw file
                            // and the caller still gets a working .ts.
                        }

                        File srcToEncrypt = (mp4File != null && mp4File.exists()) ? mp4File : rawFile;

                        String baseName = (filenameArg != null && !filenameArg.isEmpty())
                            ? filenameArg
                            : ("hls_" + System.currentTimeMillis());
                        // Normalize: strip whatever extension the caller gave us and
                        // reattach the extension that matches the actual transcoded result.
                        if (baseName.toLowerCase().endsWith(".ts")
                            || baseName.toLowerCase().endsWith(".mp4")) {
                            baseName = stripExt(baseName);
                        }
                        String finalExt = srcToEncrypt.getName().endsWith(".mp4") ? ".mp4" : ".ts";
                        finalFile = uniqueFile(mediaDir, baseName + finalExt);
                        finalName = finalFile.getName();
                        cleanupOnError = finalFile;

                        try (FileInputStream fis = new FileInputStream(srcToEncrypt);
                             FileOutputStream fos = new FileOutputStream(finalFile)) {
                            fos.write(iv);
                            try (CipherOutputStream cos = new CipherOutputStream(fos, cipher)) {
                                byte[] buf = new byte[32768];
                                int n;
                                while ((n = fis.read(buf)) > 0) cos.write(buf, 0, n);
                            }
                        }
                    } finally {
                        try { if (rawFile != null) rawFile.delete(); } catch (Exception ignored) {}
                        try { if (mp4File != null && mp4File != rawFile) mp4File.delete(); } catch (Exception ignored) {}
                    }
                } else {
                    // Direct (non-HLS) — keep the streaming path unchanged.
                    HttpURLConnection conn = openConnection(url, referer, headersObj);
                    try {
                        int status = conn.getResponseCode();
                        if (status >= 400) {
                            throw new Exception("HTTP " + status + " from " + url);
                        }
                        String cd = conn.getHeaderField("Content-Disposition");
                        String ct = conn.getContentType();
                        String name = (filenameArg != null && !filenameArg.isEmpty())
                            ? filenameArg
                            : inferFilename(url, cd, ct, false);
                        finalFile = uniqueFile(mediaDir, name);
                        finalName = finalFile.getName();
                        cleanupOnError = finalFile;

                        long total = conn.getContentLength();
                        InputStream in = conn.getInputStream();
                        try (FileOutputStream fos = new FileOutputStream(finalFile)) {
                            fos.write(iv);
                            try (CipherOutputStream cos = new CipherOutputStream(fos, cipher)) {
                                byte[] buf = new byte[32768];
                                long done = 0;
                                int n;
                                while ((n = in.read(buf)) > 0) {
                                    cos.write(buf, 0, n);
                                    done += n;
                                    notifyProgress(url, "downloading", done,
                                        total > 0 ? total : 0, finalName);
                                }
                            }
                        } finally {
                            try { in.close(); } catch (Exception ignored) {}
                        }
                    } finally {
                        conn.disconnect();
                    }
                }

                long finalSize = finalFile.length();
                notifyProgress(url, "done", finalSize, finalSize, finalName);
                cleanupOnError = null; // success

                JSObject ret = new JSObject();
                ret.put("success", true);
                ret.put("path", "sovereign_media/" + finalName);
                ret.put("filename", finalName);
                ret.put("size", finalSize);
                call.resolve(ret);
            } catch (Exception e) {
                if (cleanupOnError != null && cleanupOnError.exists()) {
                    try { cleanupOnError.delete(); } catch (Exception ignored) {}
                }
                call.reject("download failed: " + e.getMessage());
            }
        }).start();
    }

    // ---------- Raw byte download (unencrypted, kept for older callers) ----------

    @PluginMethod
    public void downloadBytes(PluginCall call) {
        final String url = call.getString("url");
        final String referer = call.getString("referer", "");
        final JSONObject headersObj = call.getObject("headers", null);

        if (url == null || url.isEmpty()) {
            call.reject("url is required");
            return;
        }

        new Thread(() -> {
            try {
                ensureCookieManager();
                byte[] bytes = downloadRaw(url, referer, headersObj);
                JSObject ret = new JSObject();
                ret.put("bodyBase64", Base64.encodeToString(bytes, Base64.NO_WRAP));
                ret.put("size", bytes.length);
                call.resolve(ret);
            } catch (Exception e) {
                call.reject("download failed: " + e.getMessage());
            }
        }).start();
    }

    // ---------- Repairs already-ripped .ts files in the vault ----------
    //
    // Reads the encrypted vault file, decrypts it, transmuxes to .mp4,
    // re-encrypts with a fresh IV, and deletes the old one. Called from
    // RippedMedia.jsx's "→ MP4" button next to legacy .ts entries.

    @PluginMethod
    public void remuxVaultFile(PluginCall call) {
        final String filename = call.getString("filename");
        final String vaultKey = call.getString("vaultKey");

        if (filename == null || filename.isEmpty()) {
            call.reject("filename is required");
            return;
        }
        if (vaultKey == null || vaultKey.isEmpty()) {
            call.reject("vaultKey is required");
            return;
        }

        new Thread(() -> {
            File tempTs = null;
            File tempMp4 = null;
            try {
                File mediaDir = new File(getContext().getFilesDir(), "sovereign_media");
                File srcFile = new File(mediaDir, filename);
                if (!srcFile.exists()) {
                    call.reject("Vault file not found: " + filename);
                    return;
                }

                byte[] combined = readFileBytes(srcFile);
                if (combined.length <= IV_BYTES + TAG_BITS / 8) {
                    call.reject("Vault file too small to be valid");
                    return;
                }

                byte[] keyBytes = pbkdf2HmacSha256(
                    vaultKey.getBytes(StandardCharsets.UTF_8),
                    SALT.getBytes(StandardCharsets.UTF_8),
                    PBKDF2_ITERATIONS,
                    AES_KEY_BITS / 8);
                SecretKeySpec aesKey = new SecretKeySpec(keyBytes, "AES");

                byte[] fileIv = new byte[IV_BYTES];
                System.arraycopy(combined, 0, fileIv, 0, IV_BYTES);
                byte[] ciphertext = new byte[combined.length - IV_BYTES];
                System.arraycopy(combined, IV_BYTES, ciphertext, 0, ciphertext.length);

                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, aesKey, new GCMParameterSpec(TAG_BITS, fileIv));
                byte[] plain = cipher.doFinal(ciphertext);

                File tempDir = getContext().getCacheDir();
                tempTs = File.createTempFile("remux_in_", ".ts", tempDir);
                try (FileOutputStream fos = new FileOutputStream(tempTs)) {
                    fos.write(plain);
                }

                tempMp4 = transmuxToMp4(tempTs, tempDir);
                byte[] mp4Bytes = readFileBytes(tempMp4);

                byte[] newIv = new byte[IV_BYTES];
                new SecureRandom().nextBytes(newIv);
                Cipher newCipher = Cipher.getInstance("AES/GCM/NoPadding");
                newCipher.init(Cipher.ENCRYPT_MODE, aesKey, new GCMParameterSpec(TAG_BITS, newIv));
                byte[] newCiphertext = newCipher.doFinal(mp4Bytes);

                ByteArrayOutputStream out = new ByteArrayOutputStream();
                out.write(newIv);
                out.write(newCiphertext);

                File newFile = uniqueFile(mediaDir, stripExt(filename) + ".mp4");
                try (FileOutputStream fos = new FileOutputStream(newFile)) {
                    fos.write(out.toByteArray());
                }

                try { srcFile.delete(); } catch (Exception ignored) {}

                JSObject ret = new JSObject();
                ret.put("success", true);
                ret.put("filename", newFile.getName());
                ret.put("size", newFile.length());
                call.resolve(ret);
            } catch (Exception e) {
                call.reject("remux failed: " + e.getMessage());
            } finally {
                try { if (tempTs != null) tempTs.delete(); } catch (Exception ignored) {}
                try { if (tempMp4 != null) tempMp4.delete(); } catch (Exception ignored) {}
            }
        }).start();
    }

    // ---------- HTTP helpers ----------

    private void applyHeaders(HttpURLConnection conn, String url, String referer,
                              JSONObject headersObj) {
        try {
            if (referer != null && !referer.isEmpty()) {
                conn.setRequestProperty("Referer", referer);
            }
            String cookie = CookieManager.getInstance().getCookie(url);
            if (cookie != null && !cookie.isEmpty()) {
                conn.setRequestProperty("Cookie", cookie);
            }
            if (headersObj != null) {
                Iterator<String> keys = headersObj.keys();
                while (keys.hasNext()) {
                    String name = keys.next();
                    String value = headersObj.optString(name, "");
                    if (!value.isEmpty()) conn.setRequestProperty(name, value);
                }
            }
        } catch (Exception ignored) {}
    }

    private HttpURLConnection openConnection(String url, String referer,
                                             JSONObject headersObj) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(120000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", MOBILE_CHROME_UA);
        conn.setRequestProperty("Accept", "*/*");
        applyHeaders(conn, url, referer, headersObj);
        return conn;
    }

    private byte[] downloadRaw(String url, String referer, JSONObject headersObj) throws Exception {
        HttpURLConnection conn = openConnection(url, referer, headersObj);
        try {
            int status = conn.getResponseCode();
            InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (in == null) in = conn.getInputStream();
            return readAll(in);
        } finally {
            conn.disconnect();
        }
    }

    private String downloadText(String url, String referer, JSONObject headersObj) throws Exception {
        byte[] bytes = downloadRaw(url, referer, headersObj);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private byte[] readAll(InputStream in) throws Exception {
        if (in == null) return new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toByteArray();
    }

    private byte[] readFileBytes(File f) throws Exception {
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] bytes = new byte[(int) f.length()];
            int offset = 0;
            int n;
            while (offset < bytes.length &&
                   (n = fis.read(bytes, offset, bytes.length - offset)) > 0) {
                offset += n;
            }
            return bytes;
        }
    }

    // ---------- HLS engine ----------
    //
    // Walks the playlist sequentially. Tracks per-segment key state (rotations,
    // METHOD=NONE) and per-segment init segment (EXT-X-MAP for fMP4/cmaf).
    // Returns a temp file: .mp4 if the playlist used EXT-X-MAP, .ts otherwise.
    // Caller is responsible for deleting the temp file.

    private File streamHlsToTempFile(String m3u8Url, String referer, JSONObject headersObj,
                                     File tempDir, String filenameForProgress) throws Exception {
        notifyProgress(m3u8Url, "playlist", 0, 0, filenameForProgress);

        String playlistText = downloadText(m3u8Url, referer, headersObj);
        detectDrmInPlaylist(playlistText);

        // Master playlist -> follow the highest-bandwidth variant.
        if (playlistText.contains("#EXT-X-STREAM-INF")) {
            String variantUrl = findBestVariantUrl(playlistText, m3u8Url);
            if (variantUrl != null) {
                m3u8Url = variantUrl;
                playlistText = downloadText(variantUrl, referer, headersObj);
                detectDrmInPlaylist(playlistText);
            }
        }

        List<HlsSegment> segments = parsePlaylist(playlistText, m3u8Url);
        if (segments.isEmpty()) throw new Exception("HLS playlist has no segments");

        // Sequence number of the first segment; used for IV derivation when the
        // playlist doesn't specify an explicit IV.
        long mediaSequence = 0;
        Matcher seqM = Pattern.compile("#EXT-X-MEDIA-SEQUENCE:(\\d+)").matcher(playlistText);
        if (seqM.find()) {
            try { mediaSequence = Long.parseLong(seqM.group(1)); } catch (Exception ignored) {}
        }

        boolean hasInit = false;
        for (HlsSegment s : segments) {
            if (s.initUrl != null) { hasInit = true; break; }
        }

        File tempFile = File.createTempFile("hls_raw_", hasInit ? ".mp4" : ".ts", tempDir);

        // Cache key bytes by URL so a fixed key isn't refetched 400 times.
        Map<String, byte[]> keyCache = new HashMap<>();
        // Track which init segments we've already prepended so they aren't
        // embedded multiple times if the map stays constant.
        Set<String> writtenInits = new HashSet<>();

        long total = segments.size();
        try (FileOutputStream out = new FileOutputStream(tempFile)) {
            for (int i = 0; i < segments.size(); i++) {
                HlsSegment seg = segments.get(i);
                notifyProgress(m3u8Url, "segments", i, total, filenameForProgress);

                // Init segment (fMP4 / cmaf)
                if (seg.initUrl != null && !writtenInits.contains(seg.initUrl)) {
                    try {
                        byte[] initBytes = downloadRaw(seg.initUrl, referer, headersObj);
                        if (initBytes != null && initBytes.length > 0) {
                            out.write(initBytes);
                            writtenInits.add(seg.initUrl);
                        }
                    } catch (Exception ignored) {}
                }

                // Media segment
                try {
                    byte[] segBytes = downloadRaw(seg.url, referer, headersObj);
                    if (segBytes == null || segBytes.length == 0) continue;

                    byte[] plain = segBytes;
                    HlsKey key = seg.key;
                    if (key != null && key.enabled && key.isAes128 && key.url != null) {
                        byte[] keyBytes = keyCache.get(key.url);
                        if (keyBytes == null) {
                            byte[] resp = downloadRaw(key.url, referer, headersObj);
                            if (resp == null || resp.length < 16) {
                                throw new Exception("HLS AES-128 key fetch returned invalid data");
                            }
                            keyBytes = new byte[16];
                            System.arraycopy(resp, 0, keyBytes, 0, 16);
                            keyCache.put(key.url, keyBytes);
                        }
                        byte[] segIv = key.iv != null ? key.iv : deriveIv(mediaSequence + i);
                        plain = decryptAes128Cbc(segBytes, keyBytes, segIv);
                    }
                    out.write(plain);
                } catch (Exception segErr) {
                    // Skip one bad segment rather than killing the whole rip.
                }
            }
        }
        notifyProgress(m3u8Url, "segments", total, total, filenameForProgress);
        return tempFile;
    }

    /**
     * Parse a media playlist into a list of segments, each tagged with the key
     * state and init segment that were active at that point in the playlist.
     * Handles:
     *  - Multiple #EXT-X-KEY tags (key rotations)
     *  - #EXT-X-KEY:METHOD=NONE (return to cleartext)
     *  - #EXT-X-MAP for fMP4/cmaf init segments
     */
    private List<HlsSegment> parsePlaylist(String playlist, String baseUrl) {
        List<HlsSegment> segments = new ArrayList<>();
        HlsKey currentKey = new HlsKey(); // disabled by default
        String currentInit = null;

        for (String line : playlist.split("\\r?\\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;

            if (t.startsWith("#EXT-X-KEY:")) {
                currentKey = parseKeyAttributes(t.substring("#EXT-X-KEY:".length()), baseUrl);
            } else if (t.startsWith("#EXT-X-MAP:")) {
                Matcher m = Pattern.compile("URI=\"([^\"]+)\"").matcher(t);
                if (m.find()) {
                    currentInit = resolveUrl(baseUrl, m.group(1));
                }
            } else if (t.startsWith("#")) {
                // Other tag we don't need
            } else {
                HlsSegment seg = new HlsSegment();
                seg.url = resolveUrl(baseUrl, t);
                seg.key = currentKey;
                seg.initUrl = currentInit;
                segments.add(seg);
            }
        }
        return segments;
    }

    private HlsKey parseKeyAttributes(String attrs, String baseUrl) {
        HlsKey key = new HlsKey();

        Matcher methodM = Pattern.compile("METHOD=([A-Z0-9\\-]+)",
            Pattern.CASE_INSENSITIVE).matcher(attrs);
        if (methodM.find()) {
            String method = methodM.group(1).toUpperCase();
            if ("NONE".equals(method)) {
                key.enabled = false;
            } else if ("AES-128".equals(method)) {
                key.enabled = true;
                key.isAes128 = true;
            } else if ("SAMPLE-AES".equals(method)) {
                key.enabled = true;
                key.isSampleAes = true;
            }
        }

        Matcher uriM = Pattern.compile("URI=\"([^\"]+)\"").matcher(attrs);
        if (uriM.find()) {
            key.url = resolveUrl(baseUrl, uriM.group(1));
        }

        Matcher ivM = Pattern.compile("IV=0x([0-9A-Fa-f]+)").matcher(attrs);
        if (ivM.find()) {
            String hex = ivM.group(1);
            while (hex.length() < 32) hex = "0" + hex;
            if (hex.length() > 32) hex = hex.substring(0, 32);
            byte[] ivBytes = new byte[16];
            for (int i = 0; i < 16; i++) {
                ivBytes[i] = (byte) Integer.parseInt(
                    hex.substring(i * 2, i * 2 + 2), 16);
            }
            key.iv = ivBytes;
        }
        return key;
    }

    private void detectDrmInPlaylist(String playlist) throws Exception {
        if (playlist == null) return;
        String upper = playlist.toUpperCase();
        // SAMPLE-AES = Widevine / PlayReady. Cannot decrypt without the CDM.
        if (upper.contains("METHOD=SAMPLE-AES")) {
            throw new Exception(
                "DRM_PROTECTED: SAMPLE-AES (Widevine/PlayReady). Hardware CDM required to decrypt.");
        }
        if (upper.contains("WIDEVINE") || upper.contains("PLAYREADY")) {
            throw new Exception(
                "DRM_PROTECTED: Widevine/PlayReady signalled in playlist.");
        }
    }

    private byte[] decryptAes128Cbc(byte[] ciphertext, byte[] key16, byte[] iv16) throws Exception {
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(Cipher.DECRYPT_MODE,
            new SecretKeySpec(key16, "AES"),
            new IvParameterSpec(iv16));
        return c.doFinal(ciphertext);
    }

    private byte[] deriveIv(long sequenceNumber) {
        byte[] iv = new byte[16];
        long n = sequenceNumber;
        for (int i = 15; i >= 0 && n != 0; i--) {
            iv[i] = (byte) (n & 0xFF);
            n >>>= 8;
        }
        return iv;
    }

    private String findBestVariantUrl(String playlist, String baseUrl) {
        String[] lines = playlist.split("\\r?\\n");
        long bestBandwidth = -1;
        String bestUrl = null;
        boolean expectUrl = false;
        long pendingBandwidth = -1;

        for (String line : lines) {
            String t = line.trim();
            if (t.startsWith("#EXT-X-STREAM-INF")) {
                Matcher bwM = Pattern.compile("BANDWIDTH=(\\d+)").matcher(t);
                pendingBandwidth = bwM.find() ? Long.parseLong(bwM.group(1)) : 0;
                expectUrl = true;
                continue;
            }
            if (expectUrl && !t.isEmpty() && !t.startsWith("#")) {
                if (pendingBandwidth > bestBandwidth) {
                    bestBandwidth = pendingBandwidth;
                    bestUrl = resolveUrl(baseUrl, t);
                }
                expectUrl = false;
            }
        }
        return bestUrl;
    }

    private String resolveUrl(String baseUrl, String relative) {
        if (relative == null || relative.isEmpty()) return baseUrl;
        String rel = relative.trim();
        if (rel.startsWith("http://") || rel.startsWith("https://")) return rel;
        if (rel.startsWith("//")) {
            try {
                URL u = new URL(baseUrl);
                return u.getProtocol() + ":" + rel;
            } catch (Exception e) { return rel; }
        }
        try {
            return new URL(new URL(baseUrl), rel).toString();
        } catch (Exception e) {
            return baseUrl.substring(0, baseUrl.lastIndexOf('/') + 1) + rel;
        }
    }

    // ---------- Media3 Transformer: TS/fMP4 -> canonical MP4 ----------
    //
    // Blocks the caller thread until Transformer reports completion or error.
    // The Transformer must run on the main thread (its default Looper), so we
    // post the start call and wait on a CountDownLatch.

    private File transmuxToMp4(File inputFile, File outputDir) throws Exception {
        File outputFile = uniqueFile(outputDir, stripExt(inputFile.getName()) + ".mp4");

        CountDownLatch latch = new CountDownLatch(1);
        final boolean[] success = { false };
        final String[] errorMsg = { null };

        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                Transformer transformer = new Transformer.Builder(getContext())
                    .addListener(new Transformer.Listener() {
                        @Override
                        public void onCompleted(Composition composition, ExportResult exportResult) {
                            success[0] = true;
                            latch.countDown();
                        }
                        @Override
                        public void onError(Composition composition, ExportResult exportResult,
                                            ExportException e) {
                            errorMsg[0] = e != null ? e.getMessage() : "unknown";
                            latch.countDown();
                        }
                    })
                    .build();
                MediaItem item = MediaItem.fromUri(Uri.fromFile(inputFile));
                transformer.start(item, outputFile.getAbsolutePath());
            } catch (Exception e) {
                errorMsg[0] = e.getMessage();
                latch.countDown();
            }
        });

        if (!latch.await(10, TimeUnit.MINUTES)) {
            throw new Exception("Transmux timed out");
        }
        if (!success[0]) {
            try { if (outputFile.exists()) outputFile.delete(); } catch (Exception ignored) {}
            throw new Exception("Transmux failed: " +
                (errorMsg[0] != null ? errorMsg[0] : "unknown"));
        }
        return outputFile;
    }

    private String stripExt(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    // ---------- Filename inference ----------

    private String inferFilename(String url, String contentDisposition,
                                 String contentType, boolean isHls) {
        if (contentDisposition != null && !contentDisposition.isEmpty()) {
            Matcher m = Pattern.compile("filename\\*=UTF-8''([^;,\\s]+)",
                    Pattern.CASE_INSENSITIVE).matcher(contentDisposition);
            if (m.find()) {
                try { return sanitize(URLDecoder.decode(m.group(1), "UTF-8")); }
                catch (Exception ignored) {}
            }
            m = Pattern.compile("filename=\"([^\"]+)\"",
                    Pattern.CASE_INSENSITIVE).matcher(contentDisposition);
            if (m.find()) return sanitize(m.group(1));
            m = Pattern.compile("filename=([^;\\s]+)",
                    Pattern.CASE_INSENSITIVE).matcher(contentDisposition);
            if (m.find()) return sanitize(m.group(1).trim());
        }

        if (!isHls) {
            try {
                URL u = new URL(url);
                String p = u.getPath();
                if (p != null && p.contains("/")) {
                    String last = p.substring(p.lastIndexOf('/') + 1);
                    if (!last.isEmpty() && last.contains(".")) {
                        return sanitize(last);
                    }
                }
            } catch (Exception ignored) {}
        }

        String ext = extFromContentType(contentType);
        if (ext == null) ext = isHls ? "ts" : "bin";
        return "rip_" + System.currentTimeMillis() + "." + ext;
    }

    private String extFromContentType(String ct) {
        if (ct == null) return null;
        String l = ct.toLowerCase();
        if (l.contains("video/mp4")) return "mp4";
        if (l.contains("video/webm")) return "webm";
        if (l.contains("video/mp2t")) return "ts";
        if (l.contains("video/x-matroska")) return "mkv";
        if (l.contains("video/quicktime")) return "mov";
        if (l.contains("audio/mpeg")) return "mp3";
        if (l.contains("audio/mp4")) return "m4a";
        if (l.contains("audio/webm")) return "webm";
        if (l.contains("audio/ogg")) return "ogg";
        if (l.contains("audio/wav")) return "wav";
        if (l.contains("image/jpeg")) return "jpg";
        if (l.contains("image/png")) return "png";
        if (l.contains("image/gif")) return "gif";
        if (l.contains("image/webp")) return "webp";
        if (l.contains("application/vnd.apple.mpegurl")) return "m3u8";
        if (l.contains("application/x-mpegurl")) return "m3u8";
        return null;
    }

    private String sanitize(String name) {
        if (name == null) return "rip_" + System.currentTimeMillis();
        String s = name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        if (s.isEmpty()) return "rip_" + System.currentTimeMillis();
        if (s.length() > 100) {
            int dot = s.lastIndexOf('.');
            if (dot > 20) {
                s = s.substring(0, 60) + s.substring(dot);
            } else {
                s = s.substring(0, 100);
            }
        }
        return s;
    }

    private File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        return new File(dir, base + "_" + System.currentTimeMillis() + ext);
    }

    // ---------- AES-256-GCM encryption (matches WebCrypto on the JS side) ----------

    private byte[] encrypt(String vaultKey, byte[] plaintext) throws Exception {
        byte[] keyBytes = pbkdf2HmacSha256(
            vaultKey.getBytes(StandardCharsets.UTF_8),
            SALT.getBytes(StandardCharsets.UTF_8),
            PBKDF2_ITERATIONS,
            AES_KEY_BITS / 8);
        SecretKeySpec aesKey = new SecretKeySpec(keyBytes, "AES");

        byte[] iv = new byte[IV_BYTES];
        new SecureRandom().nextBytes(iv);

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        GCMParameterSpec gcmSpec = new GCMParameterSpec(TAG_BITS, iv);
        cipher.init(Cipher.ENCRYPT_MODE, aesKey, gcmSpec);
        byte[] ciphertext = cipher.doFinal(plaintext);

        byte[] combined = new byte[IV_BYTES + ciphertext.length];
        System.arraycopy(iv, 0, combined, 0, IV_BYTES);
        System.arraycopy(ciphertext, 0, combined, IV_BYTES, ciphertext.length);
        return combined;
    }

    private byte[] pbkdf2HmacSha256(byte[] password, byte[] salt,
                                    int iterations, int keyLengthBytes) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(password, "HmacSHA256"));
        int hLen = 32;
        int blocks = (keyLengthBytes + hLen - 1) / hLen;
        byte[] output = new byte[blocks * hLen];
        int offset = 0;

        for (int blockIdx = 1; blockIdx <= blocks; blockIdx++) {
            ByteBuffer sb = ByteBuffer.allocate(salt.length + 4);
            sb.put(salt);
            sb.putInt(blockIdx);
            byte[] u = mac.doFinal(sb.array());
            byte[] t = u.clone();
            for (int i = 1; i < iterations; i++) {
                u = mac.doFinal(u);
                for (int j = 0; j < hLen; j++) {
                    t[j] ^= u[j];
                }
            }
            System.arraycopy(t, 0, output, offset, hLen);
            offset += hLen;
        }

        byte[] result = new byte[keyLengthBytes];
        System.arraycopy(output, 0, result, 0, keyLengthBytes);
        return result;
    }
}