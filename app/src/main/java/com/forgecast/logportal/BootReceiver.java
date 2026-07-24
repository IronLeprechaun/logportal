package com.forgecast.logportal;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Auto-starts LogcatService when the device finishes booting. Without this, the
 * service only runs after the user manually opens the app, breaking the "always-
 * on capture" guarantee across reboots.
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
            || "android.intent.action.QUICKBOOT_POWERON".equals(action)) {
            try {
                Intent serviceIntent = new Intent(context, LogcatService.class);
                context.startForegroundService(serviceIntent);
            } catch (Exception e) {
                android.util.Log.e("LogPortal", "Failed to start service on boot", e);
            }
        }
    }
}
