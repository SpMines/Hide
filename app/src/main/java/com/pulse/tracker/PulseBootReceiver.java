package com.pulse.tracker;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.core.content.ContextCompat;

public class PulseBootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !"android.intent.action.LOCKED_BOOT_COMPLETED".equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }

        Context appCtx = context.getApplicationContext();
        SharedPreferences prefs = appCtx.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE);
        String token = prefs.getString(PulseSyncService.KEY_TOKEN, "");
        if (token == null || token.trim().isEmpty()) return;

        PulseSyncWorker.schedule(appCtx);
        PulseSyncService.scheduleWatchdog(appCtx);
        PulseSyncService.tryRebindNotifListener(appCtx);

        try {
            Intent svc = new Intent(appCtx, PulseSyncService.class);
            svc.setPackage(appCtx.getPackageName());
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(appCtx, svc);
            } else {
                appCtx.startService(svc);
            }
        } catch (Throwable ignored) {}
    }
}
