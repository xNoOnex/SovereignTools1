package com.sovereign.tools;

import android.content.Context;
import android.util.Base64;
import android.webkit.CookieManager;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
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
import java.util.Iterator;
import java.util.List;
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

    private static final class HlsKey {
        boolean isAes128 = false;
        boolean isSampleAes = false;
        String url = null;
        byte[] iv = null;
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
            int pct = (int)((done * 100L) / total);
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

                // Derive 256-bit AES key (must match WebCrypto PBKDF2 exactly).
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

                String finalName;
                File finalFile;

                if (isHls) {
                    finalName = (filenameArg != null && !filenameArg.isEmpty())
                        ? filenameArg
                        : ("hls_" + System.currentTimeMillis() + ".ts");
                    finalFile = uniqueFile(mediaDir, finalName);
                    finalName = finalFile.getName();
                    cleanupOnError = finalFile;

                    try (FileOutputStream fos = new FileOutputStream(finalFile)) {
                        fos.write(iv);
                        try (CipherOutputStream cos = new CipherOutputStream(fos, cipher)) {
                            streamHlsInto(url, referer, headersObj, cos, finalName);
                        }
                    }
                } else {
                    HttpURLConnection conn = openConnection(url, referer, headersObj);
                    try {
                        int status = conn.getResponseCode();
                        if (status >= 400) {
                            throw new Exception("HTTP " + status + " from " + url);
                        }
                        String cd = conn.getHeaderField("Content-Disposition");
                        String ct = conn.getContentType();
                        finalName = (filenameArg != null && !filenameArg.isEmpty())
                            ? filenameArg
                            : inferFilename(url, cd, ct, false);
                        finalFile = uniqueFile(mediaDir, finalName);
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

    // ---------- HLS engine: master-playlist → best variant, AES-128 decrypt, DRM detect ----------

    private void streamHlsInto(String m3u8Url, String referer, JSONObject headersObj,
                               OutputStream out, String filenameForProgress) throws Exception {
        notifyProgress(m3u8Url, "playlist", 0, 0, filenameForProgress);

        String playlistText = downloadText(m3u8Url, referer, headersObj);
        detectDrmInPlaylist(playlistText);

        // Master playlist → follow the highest-bandwidth variant.
        if (playlistText.contains("#EXT-X-STREAM-INF")) {
            String variantUrl = findBestVariantUrl(playlistText, m3u8Url);
            if (variantUrl != null) {
                m3u8Url = variantUrl;
                playlistText = downloadText(variantUrl, referer, headersObj);
                detectDrmInPlaylist(playlistText);
            }
        }

        List<String> segments = new ArrayList<>();
        for (String line : playlistText.split("\\r?\\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            segments.add(resolveUrl(m3u8Url, t));
        }
        if (segments.isEmpty()) throw new Exception("HLS playlist has no segments");

        // Parse the optional AES-128 key (premium sites commonly serve AES-128 HLS —
        // no DRM, cleanly decryptable).
        HlsKey hlsKey = parseHlsKey(playlistText, m3u8Url);
        byte[] aesKeyBytes = null;
        if (hlsKey.isAes128 && hlsKey.url != null) {
            byte[] keyResp = downloadRaw(hlsKey.url, referer, headersObj);
            if (keyResp != null && keyResp.length >= 16) {
                aesKeyBytes = new byte[16];
                System.arraycopy(keyResp, 0, aesKeyBytes, 0, 16);
            } else {
                throw new Exception("HLS AES-128 key fetch returned invalid data");
            }
        }

        // Media sequence is used to derive per-segment IVs when the playlist
        // doesn't specify one explicitly.
        long mediaSequence = 0;
        Matcher seqM = Pattern.compile("#EXT-X-MEDIA-SEQUENCE:(\\d+)").matcher(playlistText);
        if (seqM.find()) {
            try { mediaSequence = Long.parseLong(seqM.group(1)); } catch (Exception ignored) {}
        }

        long total = segments.size();
        for (int i = 0; i < segments.size(); i++) {
            String segUrl = segments.get(i);
            notifyProgress(m3u8Url, "segments", i, total, filenameForProgress);
            try {
                byte[] segBytes = downloadRaw(segUrl, referer, headersObj);
                if (segBytes != null && segBytes.length > 0) {
                    byte[] plain = segBytes;
                    if (aesKeyBytes != null) {
                        byte[] segIv = hlsKey.iv != null
                            ? hlsKey.iv
                            : deriveIv(mediaSequence + i);
                        plain = decryptAes128Cbc(segBytes, aesKeyBytes, segIv);
                    }
                    out.write(plain);
                }
            } catch (Exception segErr) {
                // Skip one bad segment rather than killing the whole rip.
            }
        }
        notifyProgress(m3u8Url, "segments", total, total, filenameForProgress);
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

    private HlsKey parseHlsKey(String playlist, String baseUrl) {
        HlsKey key = new HlsKey();
        Matcher m = Pattern.compile("#EXT-X-KEY:METHOD=([A-Z0-9\\-]+)([^\\n]*)",
                Pattern.CASE_INSENSITIVE).matcher(playlist);
        if (m.find()) {
            String method = m.group(1).toUpperCase();
            String attrs = m.group(2);
            key.isAes128 = method.equals("AES-128");
            key.isSampleAes = method.equals("SAMPLE-AES");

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
        }
        return key;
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
            iv[i] = (byte)(n & 0xFF);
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

    // ---------- Filename inference ----------

    private String inferFilename(String url, String contentDisposition,
                                 String contentType, boolean isHls) {
        // 1) Content-Disposition (server-authoritative name).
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

        // 2) URL path — skipped for HLS since the URL is usually "master.m3u8".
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

        // 3) Content-Type → extension.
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