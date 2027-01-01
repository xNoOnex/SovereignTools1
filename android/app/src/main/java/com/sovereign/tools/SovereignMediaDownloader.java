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
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

@CapacitorPlugin(name = "SovereignMediaDownloader")
public class SovereignMediaDownloader extends Plugin {

    private static final String MOBILE_CHROME_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/120.0.6099.144 Mobile Safari/537.36";

    private static final String SALT = "sovereign_salt_99";
    private static final int PBKDF2_ITERATIONS = 100000;
    private static final int AES_KEY_BITS = 256;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    // ---------- Generic native fetch (no CORS) ----------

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

    // ---------- Download + AES-256-GCM encrypt into sovereign_media ----------

    @PluginMethod
    public void downloadAndEncrypt(PluginCall call) {
        final String url = call.getString("url");
        final String referer = call.getString("referer", "");
        final String vaultKey = call.getString("vaultKey");
        final String filenameArg = call.getString("filename", null);
        final Boolean isHlsFlag = call.getBoolean("isHls", false);
        final JSONObject headersObj = call.getObject("headers", null);

        if (url == null || url.isEmpty()) {
            call.reject("url is required");
            return;
        }
        if (vaultKey == null || vaultKey.isEmpty()) {
            call.reject("vaultKey is required");
            return;
        }

        final boolean isHls = isHlsFlag != null && isHlsFlag;
        final String filename = (filenameArg != null && !filenameArg.isEmpty())
            ? filenameArg
            : "rip_" + System.currentTimeMillis() + ".bin";

        new Thread(() -> {
            try {
                byte[] mediaBytes;
                String finalName = filename;

                if (isHls || url.toLowerCase().contains(".m3u8")) {
                    mediaBytes = downloadHls(url, referer, headersObj);
                    if (!finalName.contains(".")) finalName = finalName + ".ts";
                } else {
                    mediaBytes = downloadRaw(url, referer, headersObj);
                }

                if (mediaBytes == null || mediaBytes.length == 0) {
                    call.reject("Empty media payload");
                    return;
                }

                byte[] combined = encrypt(vaultKey, mediaBytes);

                Context ctx = getContext();
                File mediaDir = new File(ctx.getFilesDir(), "sovereign_media");
                if (!mediaDir.exists()) mediaDir.mkdirs();
                File outFile = new File(mediaDir, finalName);
                try (FileOutputStream fos = new FileOutputStream(outFile)) {
                    fos.write(combined);
                }

                JSObject ret = new JSObject();
                ret.put("success", true);
                ret.put("path", "sovereign_media/" + finalName);
                ret.put("filename", finalName);
                ret.put("size", combined.length);
                ret.put("bytes", mediaBytes.length);
                call.resolve(ret);
            } catch (Exception e) {
                call.reject("download failed: " + e.getMessage());
            }
        }).start();
    }

    // ---------- Download raw bytes (unencrypted) ----------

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

    private void applyHeaders(HttpURLConnection conn, String url, String referer, JSONObject headersObj) {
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
                    conn.setRequestProperty(name, value);
                }
            }
        } catch (Exception ignored) {}
    }

    private byte[] downloadRaw(String url, String referer, JSONObject headersObj) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(120000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", MOBILE_CHROME_UA);
            conn.setRequestProperty("Accept", "*/*");
            applyHeaders(conn, url, referer, headersObj);

            int status = conn.getResponseCode();
            InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (in == null) in = conn.getInputStream();
            return readAll(in);
        } finally {
            conn.disconnect();
        }
    }

    private byte[] downloadHls(String m3u8Url, String referer, JSONObject headersObj) throws Exception {
        String currentUrl = m3u8Url;
        String playlistText = downloadText(currentUrl, referer, headersObj);

        // Master playlist → follow first variant
        if (playlistText.contains("#EXT-X-STREAM-INF")) {
            String variantUrl = findFirstVariantUrl(playlistText, currentUrl);
            if (variantUrl != null) {
                currentUrl = variantUrl;
                playlistText = downloadText(variantUrl, referer, headersObj);
            }
        }

        String baseUrl = currentUrl.substring(0, currentUrl.lastIndexOf('/') + 1);
        List<String> segmentUrls = new ArrayList<>();

        for (String line : playlistText.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;

            String abs;
            if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                abs = trimmed;
            } else if (trimmed.startsWith("/")) {
                URL u = new URL(currentUrl);
                abs = u.getProtocol() + "://" + u.getHost() +
                      (u.getPort() != -1 ? ":" + u.getPort() : "") + trimmed;
            } else {
                abs = baseUrl + trimmed;
            }
            segmentUrls.add(abs);
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (String segUrl : segmentUrls) {
            try {
                byte[] segBytes = downloadRaw(segUrl, referer, headersObj);
                if (segBytes != null && segBytes.length > 0) out.write(segBytes);
            } catch (Exception ignored) {
                // Skip a failed segment but keep stitching the rest
            }
        }
        return out.toByteArray();
    }

    private String findFirstVariantUrl(String playlist, String baseUrl) {
        String[] lines = playlist.split("\\r?\\n");
        boolean nextIsUrl = false;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                nextIsUrl = true;
                continue;
            }
            if (nextIsUrl && !trimmed.isEmpty() && !trimmed.startsWith("#")) {
                if (trimmed.startsWith("http")) return trimmed;
                return baseUrl.substring(0, baseUrl.lastIndexOf('/') + 1) + trimmed;
            }
        }
        return null;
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

    // ---------- Crypto matching WebCrypto AES-GCM byte-for-byte ----------

    private byte[] encrypt(String vaultKey, byte[] plaintext) throws Exception {
        byte[] keyBytes = pbkdf2HmacSha256(
            vaultKey.getBytes(StandardCharsets.UTF_8),
            SALT.getBytes(StandardCharsets.UTF_8),
            PBKDF2_ITERATIONS,
            AES_KEY_BITS / 8
        );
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

    private byte[] pbkdf2HmacSha256(byte[] password, byte[] salt, int iterations, int keyLengthBytes) throws Exception {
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