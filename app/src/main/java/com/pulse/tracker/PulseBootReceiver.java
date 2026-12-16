package com.pulse.tracker;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import androidx.core.content.ContextCompat;

public class PulseBootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            // Restore all saved user reminder alarms after reboot/update
            PulseReminderReceiver.restoreAllSavedAlarms(context);

            SharedPreferences prefs = context.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE);
            String token = prefs.getString(PulseSyncService.KEY_TOKEN, "");
            if (token != null && !token.isEmpty()) {
                try {
                    Intent serviceIntent = new Intent(context, PulseSyncService.class);
                    ContextCompat.startForegroundService(context, serviceIntent);
                } catch (Exception ignored) {}
                PulseSyncService.scheduleWatchdog(context);
            }
        }
    }
}
