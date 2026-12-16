package com.pulse.tracker;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

import androidx.core.app.NotificationCompat;

import org.json.JSONObject;

import java.util.Calendar;
import java.util.Iterator;

public class PulseReminderReceiver extends BroadcastReceiver {

    public static final String ACTION_TRIGGER_ALARM = "com.pulse.tracker.ACTION_TRIGGER_ALARM";
    public static final String ACTION_STOP_ALARM = "com.pulse.tracker.ACTION_STOP_ALARM";

    private static final String ALARM_CHANNEL_ID = "pulse_alarm_ring_v2";
    private static final int ALARM_NOTIF_ID = 4042;
    private static final String KEY_SAVED_ALARMS = "saved_native_alarms_json";

    private static final Object ALARM_LOCK = new Object();
    private static MediaPlayer sMediaPlayer;
    private static Vibrator sVibrator;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();

        if (ACTION_STOP_ALARM.equals(action)) {
            stopAlarm(context);
            return;
        }

        if (ACTION_TRIGGER_ALARM.equals(action)) {
            String remId = intent.getStringExtra("rem_id");
            String title = intent.getStringExtra("rem_title");
            String timeHHmm = intent.getStringExtra("rem_time");
            String repeatType = intent.getStringExtra("rem_repeat");

            if (title == null || title.trim().isEmpty()) {
                title = "Pulse Reminder";
            }

            startRinging(context, title, timeHHmm);

            if ("Daily".equalsIgnoreCase(repeatType) && remId != null && timeHHmm != null) {
                scheduleAlarm(context, remId, title, timeHHmm, "Daily");
            } else if (remId != null) {
                removeAlarmFromPrefs(context, remId);
            }
        }
    }

    private void startRinging(Context context, String title, String timeHHmm) {
        stopAlarm(context);
        createAlarmChannel(context);

        synchronized (ALARM_LOCK) {
            // 1. Start looping alarm audio on USAGE_ALARM stream
            try {
                Uri alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
                if (alarmUri == null) {
                    alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
                }
                if (alarmUri == null) {
                    alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
                }

                if (alarmUri != null) {
                    MediaPlayer mp = new MediaPlayer();
                    mp.setDataSource(context.getApplicationContext(), alarmUri);
                    AudioAttributes aa = new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build();
                    mp.setAudioAttributes(aa);
                    mp.setLooping(true);
                    mp.prepare();
                    mp.start();
                    sMediaPlayer = mp;
                }
            } catch (Exception ignored) {}

            // 2. Start continuous strong vibration
            try {
                Vibrator v = getVibrator(context);
                if (v != null && v.hasVibrator()) {
                    long[] pattern = new long[]{0, 600, 400};
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        AudioAttributes vAttrs = new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ALARM)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build();
                        v.vibrate(VibrationEffect.createWaveform(pattern, 0), vAttrs);
                    } else {
                        @SuppressWarnings("deprecation")
                        Runnable legacy = () -> v.vibrate(pattern, 0);
                        legacy.run();
                    }
                    sVibrator = v;
                }
            } catch (Exception ignored) {}
        }

        // 3. Post High-Priority Alarm Notification with "Stop Alarm" Action
        try {
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);

            Intent openIntent = new Intent(context, MainActivity.class);
            openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent openPi = PendingIntent.getActivity(context, 41, openIntent, flags);

            Intent stopIntent = new Intent(context, PulseReminderReceiver.class);
            stopIntent.setAction(ACTION_STOP_ALARM);
            PendingIntent stopPi = PendingIntent.getBroadcast(context, 42, stopIntent, flags);

            String header = (timeHHmm != null && !timeHHmm.isEmpty())
                    ? "Alarm · " + timeHHmm
                    : "Pulse Alarm";

            Notification notif = new NotificationCompat.Builder(context, ALARM_CHANNEL_ID)
                    .setContentTitle(header)
                    .setContentText(title)
                    .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setCategory(NotificationCompat.CATEGORY_ALARM)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setAutoCancel(true)
                    .setContentIntent(openPi)
                    .setFullScreenIntent(openPi, true)
                    .setDeleteIntent(stopPi)
                    .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Alarm", stopPi)
                    .build();

            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(ALARM_NOTIF_ID, notif);
            }
        } catch (Exception ignored) {}
    }

    public static void stopAlarm(Context context) {
        synchronized (ALARM_LOCK) {
            if (sMediaPlayer != null) {
                try {
                    if (sMediaPlayer.isPlaying()) {
                        sMediaPlayer.stop();
                    }
                } catch (Exception ignored) {}
                try {
                    sMediaPlayer.reset();
                    sMediaPlayer.release();
                } catch (Exception ignored) {}
                sMediaPlayer = null;
            }

            if (sVibrator != null) {
                try {
                    sVibrator.cancel();
                } catch (Exception ignored) {}
                sVibrator = null;
            }
        }

        if (context != null) {
            try {
                Vibrator v = getVibrator(context);
                if (v != null) v.cancel();
            } catch (Exception ignored) {}

            try {
                NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(ALARM_NOTIF_ID);
            } catch (Exception ignored) {}
        }
    }

    public static void vibrateOnce(Context context, long[] pattern) {
        if (context == null) return;
        try {
            Vibrator v = getVibrator(context);
            if (v == null || !v.hasVibrator()) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build();
                v.vibrate(VibrationEffect.createWaveform(pattern, -1), attrs);
            } else {
                @SuppressWarnings("deprecation")
                Runnable legacy = () -> v.vibrate(pattern, -1);
                legacy.run();
            }
        } catch (Exception ignored) {}
    }

    private static Vibrator getVibrator(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            VibratorManager vm = (VibratorManager) context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
            return vm != null ? vm.getDefaultVibrator() : null;
        } else {
            @SuppressWarnings("deprecation")
            Vibrator v = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
            return v;
        }
    }

    private static void createAlarmChannel(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = context.getSystemService(NotificationManager.class);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(
                    ALARM_CHANNEL_ID,
                    "Pulse Reminder Alarms",
                    NotificationManager.IMPORTANCE_HIGH
            );
            ch.setDescription("Scheduled reminder alarms");
            ch.setSound(null, null); // MediaPlayer plays the looping alarm sound
            ch.enableVibration(true);
            ch.enableLights(true);
            ch.setBypassDnd(true);
            nm.createNotificationChannel(ch);
        }
    }

    public static void scheduleAlarm(Context context, String id, String title, String timeHHmm, String repeatType) {
        if (context == null || id == null || timeHHmm == null || !timeHHmm.contains(":")) return;
        try {
            String[] parts = timeHHmm.trim().split(":");
            int hour = Integer.parseInt(parts[0]);
            int minute = Integer.parseInt(parts[1]);

            Calendar cal = Calendar.getInstance();
            cal.set(Calendar.HOUR_OF_DAY, hour);
            cal.set(Calendar.MINUTE, minute);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);

            if (cal.getTimeInMillis() <= System.currentTimeMillis() + 1000L) {
                cal.add(Calendar.DAY_OF_YEAR, 1);
            }

            saveAlarmToPrefs(context, id, title, timeHHmm, repeatType != null ? repeatType : "Once");

            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;

            int reqCode = Math.abs(id.hashCode()) + 10000;
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);

            Intent triggerIntent = new Intent(context, PulseReminderReceiver.class);
            triggerIntent.setAction(ACTION_TRIGGER_ALARM);
            triggerIntent.putExtra("rem_id", id);
            triggerIntent.putExtra("rem_title", title);
            triggerIntent.putExtra("rem_time", timeHHmm);
            triggerIntent.putExtra("rem_repeat", repeatType != null ? repeatType : "Once");
            PendingIntent operationPi = PendingIntent.getBroadcast(context, reqCode, triggerIntent, flags);

            Intent showIntent = new Intent(context, MainActivity.class);
            PendingIntent showPi = PendingIntent.getActivity(context, reqCode + 1, showIntent, flags);

            AlarmManager.AlarmClockInfo info = new AlarmManager.AlarmClockInfo(cal.getTimeInMillis(), showPi);
            am.setAlarmClock(info, operationPi);
        } catch (Exception ignored) {}
    }

    public static void cancelAlarm(Context context, String id) {
        if (context == null || id == null) return;
        removeAlarmFromPrefs(context, id);
        try {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            int reqCode = Math.abs(id.hashCode()) + 10000;
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
            Intent triggerIntent = new Intent(context, PulseReminderReceiver.class);
            triggerIntent.setAction(ACTION_TRIGGER_ALARM);
            PendingIntent pi = PendingIntent.getBroadcast(context, reqCode, triggerIntent, flags);
            am.cancel(pi);
        } catch (Exception ignored) {}
    }

    private static void saveAlarmToPrefs(Context context, String id, String title, String timeHHmm, String repeatType) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE);
            JSONObject root = new JSONObject(prefs.getString(KEY_SAVED_ALARMS, "{}"));
            JSONObject item = new JSONObject();
            item.put("title", title);
            item.put("time", timeHHmm);
            item.put("repeat", repeatType);
            root.put(id, item);
            prefs.edit().putString(KEY_SAVED_ALARMS, root.toString()).apply();
        } catch (Exception ignored) {}
    }

    private static void removeAlarmFromPrefs(Context context, String id) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE);
            JSONObject root = new JSONObject(prefs.getString(KEY_SAVED_ALARMS, "{}"));
            root.remove(id);
            prefs.edit().putString(KEY_SAVED_ALARMS, root.toString()).apply();
        } catch (Exception ignored) {}
    }

    public static void restoreAllSavedAlarms(Context context) {
        if (context == null) return;
        try {
            SharedPreferences prefs = context.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE);
            JSONObject root = new JSONObject(prefs.getString(KEY_SAVED_ALARMS, "{}"));
            Iterator<String> keys = root.keys();
            while (keys.hasNext()) {
                String id = keys.next();
                JSONObject item = root.optJSONObject(id);
                if (item != null) {
                    scheduleAlarm(
                            context,
                            id,
                            item.optString("title", "Pulse Reminder"),
                            item.optString("time", ""),
                            item.optString("repeat", "Once")
                    );
                }
            }
        } catch (Exception ignored) {}
    }
}
