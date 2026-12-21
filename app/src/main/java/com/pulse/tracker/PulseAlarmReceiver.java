package com.pulse.tracker;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.core.content.ContextCompat;

public class PulseAlarmReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null) return;
        Context appCtx = context.getApplicationContext();
        SharedPreferences prefs = appCtx.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE);
        String token = prefs.getString(PulseSyncService.KEY_TOKEN, "");

        PulseSyncWorker.schedule(appCtx);
        PulseSyncService.tryRebindNotifListener(appCtx);

        if (token != null && !token.trim().isEmpty()) {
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

        PulseSyncService.scheduleWatchdog(appCtx);
    }
}
