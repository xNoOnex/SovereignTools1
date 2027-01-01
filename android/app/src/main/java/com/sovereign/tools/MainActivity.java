package com.sovereign.tools;

import android.os.Bundle;
import android.content.Intent;
import android.net.Uri;
import android.os.Environment;
import android.provider.Settings;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(SecurityToggle.class);
        registerPlugin(StealthBrowser.class);
        registerPlugin(ShizukuRunner.class);
        registerPlugin(MeshNodePlugin.class);

        // Previously unregistered bridges -- every JS call to these was failing silently.
        registerPlugin(StorageIntentBridge.class);
        registerPlugin(AlarmIntentBridge.class);
        registerPlugin(WakeLockBridge.class);
        registerPlugin(GlobalPermissionsBridge.class);
        registerPlugin(ScreenshotShieldPlugin.class);
        registerPlugin(SovereignGattPlugin.class);
        registerPlugin(SovereignMediaDownloader.class);
        registerPlugin(ScreenRecorderPlugin.class);

        super.onCreate(savedInstanceState);
        
        // Restore Sovereign Screenshot Shield on Boot
        getWindow().setFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE, android.view.WindowManager.LayoutParams.FLAG_SECURE);

        // Intercept boot sequence to force All Files Access prompt on Android 11+
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                try {
                    // Try to open the specific permission screen for Sovereign Tools
                    Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                    intent.addCategory("android.intent.category.DEFAULT");
                    intent.setData(Uri.parse(String.format("package:%s", getApplicationContext().getPackageName())));
                    startActivity(intent);
                } catch (Exception e) {
                    // Fallback to the general All Files Access settings list
                    Intent intent = new Intent();
                    intent.setAction(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
                    startActivity(intent);
                }
            }
        }
    }
}
