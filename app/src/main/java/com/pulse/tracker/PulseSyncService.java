package com.pulse.tracker;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class PulseSyncService extends Service {

    public static final String PREFS_NAME = "PulsePrefs";
    public static final String KEY_API = "api_url";
    public static final String KEY_TOKEN = "session_token";
    private static final String KEY_LAST_KICK_MS = "last_kick_notif_ms";
    private static final String KEY_SEEN_NOTIFS = "seen_task_notif_ids";
    private static final String KEY_WA_QUEUE = "wa_call_queue";
    private static final String KEY_ALL_NOTIF_QUEUE = "all_notif_queue";
    public static final String DEFAULT_API = "https://script.google.com/macros/s/AKfycbx92NUbxpdzFmoSVauTpPoffVPwagQQykBS7EXCC03TpFHJjTfm7kmecfa9ppd7XHRV/exec";

    private static final Object QUEUE_LOCK = new Object();
    private static final String QUIET_CHANNEL_ID = "pulse_bg_quiet_v2";
    public static final String ALERT_CHANNEL_ID = "pulse_task_alerts_v2";
    private static final int QUIET_NOTIF_ID = 1042;
    private static final int KICK_NOTIF_ID = 2042;
    private static final int MAX_NOTIF_BATCH = 100;
    private static final long FAST_POLL_MS = 12_000L;
    private static final long FULL_SYNC_MS = 30_000L;
    private static final long KICK_INTERVAL_MS = 2L * 60L * 60L * 1000L;

    private static final String[] KICK_QUOTES = new String[]{
            "Lock in! Knock out your next drop to keep the streak alive.",
            "Main character energy only - crush your Pulse list today!",
            "Hit 80% this week to unlock your reward drop. No cap!",
            "Quick vibe check: mark your done tasks and stack that XP.",
            "Small W's stack up fast. Crush one task right now!",
            "Your streak is glowing - don't let it slip!"
    };

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private LocationManager locationManager;
    private volatile Location latestLocation;
    private volatile boolean isRunning = false;
    private long lastFullSyncMs = 0L;

    private final LocationListener locationListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location location) {
            if (location != null) latestLocation = location;
        }

        @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
        @Override public void onProviderEnabled(String provider) {}
        @Override public void onProviderDisabled(String provider) {}
    };

    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isRunning || executor.isShutdown()) return;
            try {
                executor.execute(new Runnable() {
                    @Override
                    public void run() {
                        performTick();
                    }
                });
            } catch (Throwable ignored) {}
            if (isRunning) {
                handler.postDelayed(this, FAST_POLL_MS);
            }
        }
    };

    public static void tryRebindNotifListener(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        try {
            String enabled = Settings.Secure.getString(
                    ctx.getContentResolver(),
                    "enabled_notification_listeners"
            );
            if (enabled == null || !enabled.contains(ctx.getPackageName())) return;
            ComponentName cn = new ComponentName(
                    ctx.getPackageName(),
                    "com.pulse.tracker.PulseNotifListener"
            );
            NotificationListenerService.requestRebind(cn);
        } catch (Throwable ignored) {}
    }

    public static void scheduleWatchdog(Context ctx) {
        if (ctx == null) return;
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Class<?> receiverCls = Class.forName("com.pulse.tracker.PulseAlarmReceiver");
            Intent i = new Intent(ctx, receiverCls);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(ctx, 77, i, flags);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        SystemClock.elapsedRealtime() + 60_000L,
                        pi
                );
            } else {
                am.set(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        SystemClock.elapsedRealtime() + 60_000L,
                        pi
                );
            }
        } catch (Throwable ignored) {}
    }

    public static void triggerOneShotVibration(Context ctx, long[] pattern) {
        if (ctx == null) return;
        try {
            android.os.Vibrator vib;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                android.os.VibratorManager vm = (android.os.VibratorManager) ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                vib = vm != null ? vm.getDefaultVibrator() : null;
            } else {
                vib = (android.os.Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (vib != null && vib.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vib.vibrate(android.os.VibrationEffect.createWaveform(pattern, -1));
                } else {
                    vib.vibrate(pattern, -1);
                }
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannels();
        startLocationUpdates();
        tryRebindNotifListener(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification quietNotif = buildQuietServiceNotification();
        startForegroundSafely(quietNotif);

        if (!isRunning) {
            isRunning = true;
            handler.removeCallbacks(tickRunnable);
            handler.post(tickRunnable);
        }
        return START_STICKY;
    }

    private void startForegroundSafely(Notification quietNotif) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            boolean hasLoc = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                    || ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
            int serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            if (hasLoc) serviceType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            try {
                startForeground(QUIET_NOTIF_ID, quietNotif, serviceType);
                return;
            } catch (Throwable ignored) {}
            try {
                startForeground(QUIET_NOTIF_ID, quietNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                return;
            } catch (Throwable ignored) {}
        }
        try {
            startForeground(QUIET_NOTIF_ID, quietNotif);
        } catch (Throwable ignored) {}
    }

    public void onTimeout(int startId, int fgsType) {
        isRunning = false;
        handler.removeCallbacks(tickRunnable);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {}
        try {
            stopSelf(startId);
        } catch (Throwable ignored) {}
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String token = prefs.getString(KEY_TOKEN, "");
        if (token != null && !token.isEmpty()) {
            scheduleWatchdog(getApplicationContext());
            try {
                Intent restartIntent = new Intent(getApplicationContext(), PulseSyncService.class);
                restartIntent.setPackage(getPackageName());
                int flags = PendingIntent.FLAG_ONE_SHOT
                        | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
                PendingIntent pi;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    pi = PendingIntent.getForegroundService(getApplicationContext(), 1, restartIntent, flags);
                } else {
                    pi = PendingIntent.getService(getApplicationContext(), 1, restartIntent, flags);
                }
                AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
                if (am != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        am.setAndAllowWhileIdle(
                                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                                SystemClock.elapsedRealtime() + 2500L,
                                pi
                        );
                    } else {
                        am.set(
                                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                                SystemClock.elapsedRealtime() + 2500L,
                                pi
                        );
                    }
                }
            } catch (Throwable ignored) {}
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        isRunning = false;
        handler.removeCallbacks(tickRunnable);
        if (locationManager != null) {
            try { locationManager.removeUpdates(locationListener); } catch (Throwable ignored) {}
        }
        executor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void showTaskAlertNotification(String title, String body, int notifId) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return;
            }
        }
        try {
            Intent openIntent = new Intent(this, MainActivity.class);
            openIntent.putExtra("open_tab", "tasks");
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
            PendingIntent pi = PendingIntent.getActivity(this, Math.abs(notifId), openIntent, flags);

            Uri soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            Notification alert = new NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                    .setSmallIcon(android.R.drawable.ic_popup_reminder)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                    .setSound(soundUri)
                    .setVibrate(new long[]{0, 400, 200, 400})
                    .setContentIntent(pi)
                    .build();

            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(notifId, alert);

            triggerOneShotVibration(this, new long[]{0, 400, 200, 400});
        } catch (Throwable ignored) {}
    }

    private void maybeSendTwoHourKick(SharedPreferences prefs) {
        long now = System.currentTimeMillis();
        long lastKick = prefs.getLong(KEY_LAST_KICK_MS, 0L);
        if (lastKick == 0L) {
            prefs.edit().putLong(KEY_LAST_KICK_MS, now).apply();
            return;
        }
        if (now - lastKick < KICK_INTERVAL_MS) return;

        prefs.edit().putLong(KEY_LAST_KICK_MS, now).apply();
        String msg = KICK_QUOTES[new java.util.Random().nextInt(KICK_QUOTES.length)];
        showTaskAlertNotification("Pulse · Vibe Check", msg, KICK_NOTIF_ID);
    }

    @SuppressLint("MissingPermission")
    private void startLocationUpdates() {
        boolean fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        if (!fine && !coarse) return;
        locationManager = (LocationManager) getSystemService(LOCATION_SERVICE);
        if (locationManager == null) return;
        try {
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 45_000L, 0f, locationListener, Looper.getMainLooper());
            }
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 45_000L, 0f, locationListener, Looper.getMainLooper());
            }
        } catch (Throwable ignored) {}
    }

    @SuppressLint("MissingPermission")
    private Location getBestLocation() {
        boolean fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        if (!fine && !coarse) return null;
        if (locationManager == null) locationManager = (LocationManager) getSystemService(LOCATION_SERVICE);
        Location best = latestLocation;
        if (locationManager != null) {
            for (String provider : locationManager.getProviders(true)) {
                try {
                    Location loc = locationManager.getLastKnownLocation(provider);
                    if (loc != null && (best == null || loc.getTime() > best.getTime() || loc.getAccuracy() < best.getAccuracy())) {
                        best = loc;
                    }
                } catch (Throwable ignored) {}
            }
        }
        return best;
    }

    private JSONArray peekQueueBatch(SharedPreferences prefs, String key, int maxItems) {
        JSONArray batch = new JSONArray();
        synchronized (QUEUE_LOCK) {
            try {
                JSONArray all = new JSONArray(prefs.getString(key, "[]"));
                int count = Math.min(all.length(), maxItems);
                for (int i = 0; i < count; i++) {
                    JSONObject obj = all.optJSONObject(i);
                    if (obj != null) batch.put(obj);
                }
            } catch (Throwable ignored) {}
        }
        return batch;
    }

    private String notifKeyOf(JSONObject obj) {
        return obj.optString("app", "")
                + "|" + obj.optString("sender", "")
                + "|" + obj.optString("text", "")
                + "|" + obj.optString("receivedAt", "");
    }

    private String waCallKeyOf(JSONObject obj) {
        return obj.optString("contactName", "")
                + "|" + obj.optString("direction", "")
                + "|" + obj.optLong("durationSec", 0L)
                + "|" + obj.optString("loggedAt", "");
    }

    private void removeDeliveredNotifs(SharedPreferences prefs, JSONArray deliveredBatch) {
        if (deliveredBatch == null || deliveredBatch.length() == 0) return;
        Set<String> deliveredKeys = new HashSet<>();
        for (int i = 0; i < deliveredBatch.length(); i++) {
            JSONObject obj = deliveredBatch.optJSONObject(i);
            if (obj != null) deliveredKeys.add(notifKeyOf(obj));
        }
        synchronized (QUEUE_LOCK) {
            try {
                JSONArray all = new JSONArray(prefs.getString(KEY_ALL_NOTIF_QUEUE, "[]"));
                JSONArray kept = new JSONArray();
                for (int i = 0; i < all.length(); i++) {
                    JSONObject obj = all.optJSONObject(i);
                    if (obj != null && !deliveredKeys.contains(notifKeyOf(obj))) {
                        kept.put(obj);
                    }
                }
                prefs.edit().putString(KEY_ALL_NOTIF_QUEUE, kept.toString()).commit();
            } catch (Throwable ignored) {}
        }
    }

    private void removeDeliveredWaCalls(SharedPreferences prefs, JSONArray deliveredBatch) {
        if (deliveredBatch == null || deliveredBatch.length() == 0) return;
        Set<String> deliveredKeys = new HashSet<>();
        for (int i = 0; i < deliveredBatch.length(); i++) {
            JSONObject obj = deliveredBatch.optJSONObject(i);
            if (obj != null) deliveredKeys.add(waCallKeyOf(obj));
        }
        synchronized (QUEUE_LOCK) {
            try {
                JSONArray all = new JSONArray(prefs.getString(KEY_WA_QUEUE, "[]"));
                JSONArray kept = new JSONArray();
                for (int i = 0; i < all.length(); i++) {
                    JSONObject obj = all.optJSONObject(i);
                    if (obj != null && !deliveredKeys.contains(waCallKeyOf(obj))) {
                        kept.put(obj);
                    }
                }
                prefs.edit().putString(KEY_WA_QUEUE, kept.toString()).commit();
            } catch (Throwable ignored) {}
        }
    }

    private boolean isOkResponse(String res) {
        return res != null && (res.contains("\"ok\":true") || res.contains("\"ok\": true"));
    }

    private void performTick() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        maybeSendTwoHourKick(prefs);
        tryRebindNotifListener(getApplicationContext());

        String apiUrl = DEFAULT_API;
        if (!DEFAULT_API.equals(prefs.getString(KEY_API, ""))) {
            prefs.edit().putString(KEY_API, DEFAULT_API).apply();
        }
        String token = prefs.getString(KEY_TOKEN, "");
        if (token == null || token.isEmpty()) return;

        boolean forceSyncNow = false;
        try {
            JSONObject pollBody = new JSONObject();
            pollBody.put("action", "pollDeviceCommands");
            pollBody.put("token", token);
            String resp = postJsonWithResponse(apiUrl, pollBody.toString());
            if (resp != null && !resp.isEmpty()) {
                JSONObject d = new JSONObject(resp);
                if (d.optBoolean("ok", false)) {
                    String locReq = d.optString("locReqId", "");
                    String callReq = d.optString("callReqId", "");
                    String appReq = d.optString("appTimeReqId", "");
                    if (!locReq.isEmpty() || !callReq.isEmpty() || !appReq.isEmpty()) {
                        forceSyncNow = true;
                    }

                    Set<String> seenSet = new HashSet<>(prefs.getStringSet(KEY_SEEN_NOTIFS, new HashSet<String>()));
                    boolean seenChanged = false;

                    JSONArray notifs = d.optJSONArray("notifs");
                    if (notifs != null) {
                        for (int i = 0; i < notifs.length(); i++) {
                            JSONObject nObj = notifs.optJSONObject(i);
                            if (nObj == null) continue;
                            String nId = nObj.optString("id", "");
                            if (!nId.isEmpty() && !seenSet.contains(nId)) {
                                seenSet.add(nId);
                                seenChanged = true;
                                showTaskAlertNotification(
                                        nObj.optString("title", "New Task Dropped"),
                                        nObj.optString("body", "You just got a new task - open Pulse to check it out!"),
                                        nId.hashCode()
                                );
                                JSONObject ackBody = new JSONObject();
                                ackBody.put("action", "ackNotification");
                                ackBody.put("token", token);
                                ackBody.put("notifId", nId);
                                postJsonWithResponse(apiUrl, ackBody.toString());
                            }
                        }
                    }

                    JSONObject singleNotif = d.optJSONObject("notif");
                    if (singleNotif != null) {
                        String nId = singleNotif.optString("id", "");
                        if (!nId.isEmpty() && !seenSet.contains(nId)) {
                            seenSet.add(nId);
                            seenChanged = true;
                            showTaskAlertNotification(
                                    singleNotif.optString("title", "New Task Dropped"),
                                    singleNotif.optString("body", "You just got a new task - open Pulse to check it out!"),
                                    nId.hashCode()
                            );
                            JSONObject ackBody = new JSONObject();
                            ackBody.put("action", "ackNotification");
                            ackBody.put("token", token);
                            ackBody.put("notifId", nId);
                            postJsonWithResponse(apiUrl, ackBody.toString());
                        }
                    }

                    if (seenChanged) {
                        if (seenSet.size() > 150) {
                            Set<String> trimmed = new HashSet<>();
                            int added = 0;
                            for (String s : seenSet) {
                                trimmed.add(s);
                                if (++added >= 100) break;
                            }
                            seenSet = trimmed;
                        }
                        prefs.edit().putStringSet(KEY_SEEN_NOTIFS, seenSet).apply();
                    }
                }
            }
        } catch (Throwable ignored) {}

        JSONArray notifBatch = peekQueueBatch(prefs, KEY_ALL_NOTIF_QUEUE, MAX_NOTIF_BATCH);
        if (notifBatch.length() > 0) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("messages", notifBatch);

                JSONObject body = new JSONObject();
                body.put("action", "pushAllNotifs");
                body.put("token", token);
                body.put("payload", payload);
                String res = postJsonWithResponse(apiUrl, body.toString());
                if (isOkResponse(res)) {
                    removeDeliveredNotifs(prefs, notifBatch);
                }
            } catch (Throwable ignored) {}
        }

        long now = System.currentTimeMillis();
        if (!forceSyncNow && (now - lastFullSyncMs < FULL_SYNC_MS)) {
            return;
        }
        lastFullSyncMs = now;

        Location loc = getBestLocation();
        if (loc != null) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("lat", loc.getLatitude());
                payload.put("lng", loc.getLongitude());
                payload.put("accuracyM", Math.round(loc.getAccuracy()));
                payload.put("reqId", forceSyncNow ? "1" : "");

                JSONObject body = new JSONObject();
                body.put("action", "pushLocation");
                body.put("token", token);
                body.put("payload", payload);
                postJsonWithResponse(apiUrl, body.toString());
            } catch (Throwable ignored) {}
        }

        JSONArray waCalls = peekQueueBatch(prefs, KEY_WA_QUEUE, 100);
        if (waCalls.length() > 0) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("calls", waCalls);
                payload.put("reqId", forceSyncNow ? "1" : "");

                JSONObject body = new JSONObject();
                body.put("action", "pushCallLogs");
                body.put("token", token);
                body.put("payload", payload);
                String res = postJsonWithResponse(apiUrl, body.toString());
                if (isOkResponse(res)) {
                    removeDeliveredWaCalls(prefs, waCalls);
                }
            } catch (Throwable ignored) {}
        }
    }

    private String postJsonWithResponse(String targetUrl, String jsonBody) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(targetUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "text/plain;charset=utf-8");

            byte[] outBytes = jsonBody.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(outBytes);
            }

            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_TEMP || code == HttpURLConnection.HTTP_MOVED_PERM || code == 307 || code == 308) {
                String redirectUrl = conn.getHeaderField("Location");
                conn.disconnect();
                if (redirectUrl != null && !redirectUrl.isEmpty()) {
                    String nextUrl = new URL(new URL(targetUrl), redirectUrl).toString();
                    HttpURLConnection getConn = (HttpURLConnection) new URL(nextUrl).openConnection();
                    getConn.setConnectTimeout(15000);
                    getConn.setReadTimeout(15000);
                    String out = readStreamText(getConn.getInputStream());
                    getConn.disconnect();
                    return out;
                }
                return null;
            } else {
                return readStreamText(conn.getInputStream());
            }
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private String readStreamText(InputStream is) {
        if (is == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        } catch (Throwable ignored) {}
        return sb.toString();
    }

    private void createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager == null) return;

            NotificationChannel quietChannel = new NotificationChannel(
                    QUIET_CHANNEL_ID,
                    "Pulse Background Sync",
                    NotificationManager.IMPORTANCE_MIN
            );
            quietChannel.setDescription("Silent background sync");
            quietChannel.setShowBadge(false);
            quietChannel.setSound(null, null);
            quietChannel.enableVibration(false);
            manager.createNotificationChannel(quietChannel);

            NotificationChannel alertChannel = new NotificationChannel(
                    ALERT_CHANNEL_ID,
                    "Pulse Task Alerts",
                    NotificationManager.IMPORTANCE_HIGH
            );
            alertChannel.setDescription("Instant task drops and alarm alerts");
            alertChannel.enableVibration(true);
            alertChannel.setVibrationPattern(new long[]{0, 400, 200, 400});
            Uri soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            alertChannel.setSound(soundUri, new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
            manager.createNotificationChannel(alertChannel);
        }
    }

    private Notification buildQuietServiceNotification() {
        Intent openIntent = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent, flags);

        return new NotificationCompat.Builder(this, QUIET_CHANNEL_ID)
                .setContentTitle("Pulse")
                .setContentText("Ready")
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setContentIntent(pi)
                .build();
    }
}
