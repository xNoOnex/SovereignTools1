package com.sovereign.tools;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import androidx.core.app.NotificationCompat;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Foreground service that runs a MediaProjection screen capture into a
 * temporary MP4, encrypts it with the same AES-256-GCM scheme used by
 * SovereignMediaDownloader, and writes it into sovereign_media/.

 * Needed because on Android 14+ (targetSdk 34) a mediaProjection foreground
 * service is required before createVirtualDisplay() will work.
 */
public class ScreenRecordService extends Service {
    private static final String CHANNEL_ID = "ScreenRecordChannel";
    public static final String DONE_BROADCAST = "com.sovereign.tools.SCREEN_RECORD_DONE";

    private static final String SALT = "sovereign_salt_99";
    private static final int PBKDF2_ITERATIONS = 100000;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private MediaRecorder mediaRecorder;
    private File tempFile;
    private String vaultKey;
    private String filenamePrefix;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if ("STOP".equals(action)) {
            stopRecording();
            return START_NOT_STICKY;
        }

        vaultKey = intent.getStringExtra("vaultKey");
        filenamePrefix = intent.getStringExtra("filename");
        int resultCode = intent.getIntExtra("resultCode", -1);
        Intent resultData = intent.getParcelableExtra("resultData");

        Notification n = new NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Sovereign Screen Record")
            .setContentText("Capturing screen to vault...")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1, n);
        }

        startRecording(resultCode, resultData);
        return START_STICKY;
    }

    private void startRecording(int resultCode, Intent resultData) {
        try {
            MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            mediaProjection = mpm.getMediaProjection(resultCode, resultData);

            DisplayMetrics metrics = new DisplayMetrics();
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            wm.getDefaultDisplay().getRealMetrics(metrics);
            int width = metrics.widthPixels;
            int height = metrics.heightPixels;
            int dpi = metrics.densityDpi;

            tempFile = File.createTempFile("screencap_", ".mp4", getCacheDir());

            mediaRecorder = new MediaRecorder();
            mediaRecorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            mediaRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            mediaRecorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            mediaRecorder.setVideoSize(width, height);
            mediaRecorder.setVideoFrameRate(30);
            mediaRecorder.setVideoEncodingBitRate(5_000_000);
            mediaRecorder.setOutputFile(tempFile.getAbsolutePath());
            mediaRecorder.prepare();

            virtualDisplay = mediaProjection.createVirtualDisplay(
                "SovereignScreenRecorder",
                width, height, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                mediaRecorder.getSurface(),
                null, null
            );

            mediaRecorder.start();
        } catch (Exception e) {
            e.printStackTrace();
            broadcastDone(null, e.getMessage());
            stopSelf();
        }
    }

    private void stopRecording() {
        try {
            if (mediaRecorder != null) {
                mediaRecorder.stop();
                mediaRecorder.release();
                mediaRecorder = null;
            }
            if (virtualDisplay != null) {
                virtualDisplay.release();
                virtualDisplay = null;
            }
            if (mediaProjection != null) {
                mediaProjection.stop();
                mediaProjection = null;
            }

            byte[] plain = readFileBytes(tempFile);
            byte[] keyBytes = pbkdf2(vaultKey.getBytes(StandardCharsets.UTF_8),
                SALT.getBytes(StandardCharsets.UTF_8), PBKDF2_ITERATIONS, 32);
            SecretKeySpec aesKey = new SecretKeySpec(keyBytes, "AES");

            byte[] iv = new byte[IV_BYTES];
            new SecureRandom().nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, aesKey, new GCMParameterSpec(TAG_BITS, iv));
            byte[] ciphertext = cipher.doFinal(plain);

            File mediaDir = new File(getFilesDir(), "sovereign_media");
            if (!mediaDir.exists()) mediaDir.mkdirs();
            String base = (filenamePrefix != null && !filenamePrefix.isEmpty())
                ? filenamePrefix : ("screen_" + System.currentTimeMillis());
            File outFile = new File(mediaDir, base + ".mp4");

            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                fos.write(iv);
                fos.write(ciphertext);
            }

            tempFile.delete();
            broadcastDone(outFile.getName(), null);
        } catch (Exception e) {
            e.printStackTrace();
            broadcastDone(null, e.getMessage());
        } finally {
            stopSelf();
        }
    }

    private void broadcastDone(String filename, String error) {
        Intent i = new Intent(DONE_BROADCAST);
        i.putExtra("filename", filename);
        i.putExtra("error", error);
        sendBroadcast(i);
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

    private byte[] pbkdf2(byte[] password, byte[] salt, int iterations, int keyLengthBytes)
            throws Exception {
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
                for (int j = 0; j < hLen; j++) t[j] ^= u[j];
            }
            System.arraycopy(t, 0, output, offset, hLen);
            offset += hLen;
        }

        byte[] result = new byte[keyLengthBytes];
        System.arraycopy(output, 0, result, 0, keyLengthBytes);
        return result;
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "Screen Recording", NotificationManager.IMPORTANCE_LOW);
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) manager.createNotificationChannel(channel);
        }
    }
}