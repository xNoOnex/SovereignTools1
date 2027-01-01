package com.sovereign.tools;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.projection.MediaProjectionManager;
import android.os.Build;

import androidx.activity.result.ActivityResult;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;

/**
 * Capacitor bridge for the screen-recorder workaround (Widevine DRM).
 * Three calls:
 *   requestPermission() -> system MediaProjection consent dialog
 *   start({ vaultKey, filename }) -> kicks off ScreenRecordService
 *   stop() -> stops the service, waits for the encrypted vault file to land,
 *             resolves with { success, filename }
 */
@CapacitorPlugin(name = "ScreenRecorder")
public class ScreenRecorderPlugin extends Plugin {
    private static final String DONE_BROADCAST = "com.sovereign.tools.SCREEN_RECORD_DONE";

    private int lastResultCode = -1;
    private Intent lastResultData = null;
    private PluginCall pendingStopCall;
    private BroadcastReceiver stopReceiver;

    @PluginMethod
    public void requestPermission(PluginCall call) {
        MediaProjectionManager mpm = (MediaProjectionManager)
            getContext().getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        Intent intent = mpm.createScreenCaptureIntent();
        startActivityForResult(call, intent, "handlePermissionResult");
    }

    @ActivityCallback
    private void handlePermissionResult(PluginCall call, ActivityResult result) {
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) {
            call.reject("User denied screen recording permission");
            return;
        }
        lastResultCode = result.getResultCode();
        lastResultData = result.getData();

        JSObject ret = new JSObject();
        ret.put("granted", true);
        call.resolve(ret);
    }

    @PluginMethod
    public void start(PluginCall call) {
        if (lastResultData == null) {
            call.reject("Call requestPermission first");
            return;
        }
        String vaultKey = call.getString("vaultKey");
        String filename = call.getString("filename", null);
        if (vaultKey == null || vaultKey.isEmpty()) {
            call.reject("vaultKey is required");
            return;
        }

        Intent serviceIntent = new Intent(getContext(), ScreenRecordService.class);
        serviceIntent.putExtra("resultCode", lastResultCode);
        serviceIntent.putExtra("resultData", lastResultData);
        serviceIntent.putExtra("vaultKey", vaultKey);
        serviceIntent.putExtra("filename", filename != null ? filename : "");

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getContext().startForegroundService(serviceIntent);
        } else {
            getContext().startService(serviceIntent);
        }

        JSObject ret = new JSObject();
        ret.put("started", true);
        call.resolve(ret);
    }

    @PluginMethod
    public void stop(PluginCall call) {
        pendingStopCall = call;

        stopReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String filename = intent.getStringExtra("filename");
                String error = intent.getStringExtra("error");

                try { context.unregisterReceiver(this); } catch (Exception ignored) {}

                JSObject ret = new JSObject();
                if (error != null) {
                    ret.put("success", false);
                    ret.put("error", error);
                } else {
                    ret.put("success", true);
                    ret.put("filename", filename);
                }

                if (pendingStopCall != null) {
                    pendingStopCall.resolve(ret);
                    pendingStopCall = null;
                }
            }
        };

        IntentFilter filter = new IntentFilter(DONE_BROADCAST);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getContext().registerReceiver(stopReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            getContext().registerReceiver(stopReceiver, filter);
        }

        Intent serviceIntent = new Intent(getContext(), ScreenRecordService.class);
        serviceIntent.setAction("STOP");
        getContext().startService(serviceIntent);
    }
}