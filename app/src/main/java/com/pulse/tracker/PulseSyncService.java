package com.pulse.tracker;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.CallLog;
import android.provider.ContactsContract;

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
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class PulseSyncService extends Service {

    public static final String PREFS_NAME = "PulsePrefs";
    public static final String KEY_API = "api_url";
    public static final String KEY_TOKEN = "session_token";
    private static final String KEY_LAST_KICK_MS = "last_kick_notif_ms";
    private static final String KEY_LAST_NOTIF_ID = "last_alert_notif_id";
    public static final String DEFAULT_API = "https://script.google.com/macros/s/AKfycbwMl8NJqn6TXxLCDWN2Xi6djw3ZgsxKMhHrHil8ZroYOZEMBVBaUHi3uPyPufvcGwI/exec";

    private static final String CHANNEL_ID = "pulse_workspace_service";
    public static final String ALERT_CHANNEL_ID = "pulse_task_alerts";
    private static final int NOTIF_ID = 1042;
    private static final int ALERT_NOTIF_ID = 2042;
    private static final long FAST_POLL_MS = 15_000L;
    private static final long FULL_SYNC_MS = 60_000L;
    private static final long KICK_INTERVAL_MS = 2L * 60L * 60L * 1000L;

    private static final String[] KICK_QUOTES = new String[]{
            "Discipline beats motivation. Finish your next task!",
            "Small steps, big streaks. Keep your momentum alive!",
            "Check your Pulse tasks — hit 80% to unlock this week's reward!",
            "Done is better than perfect. Knock out one quick task now.",
            "Stay sharp! Update your completed tasks to boost your XP.",
            "Your streak is active — keep winning the day!"
    };

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private LocationManager locationManager;
    private volatile Location latestLocation;
    private boolean isRunning = false;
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
            executor.execute(PulseSyncService.this::performTick);
            handler.postDelayed(this, FAST_POLL_MS);
        }
    };

    public static void scheduleWatchdog(Context ctx) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(ctx, PulseAlarmReceiver.class);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(ctx, 77, i, flags);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 60_000L, pi);
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 60_000L, pi);
            }
        } catch (Exception ignored) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannels();
        startLocationUpdates();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification notif = buildServiceNotification("Pulse active");
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                boolean hasLoc = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                        || ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
                int serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
                if (hasLoc) serviceType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
                startForeground(NOTIF_ID, notif, serviceType);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Exception e) {
            try { startForeground(NOTIF_ID, notif); } catch (Exception ignored) {}
        }

        if (!isRunning) {
            isRunning = true;
            handler.removeCallbacks(tickRunnable);
            handler.post(tickRunnable);
        }
        return START_STICKY;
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
                int flags = PendingIntent.FLAG_ONE_SHOT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
                PendingIntent pi;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    pi = PendingIntent.getForegroundService(getApplicationContext(), 1, restartIntent, flags);
                } else {
                    pi = PendingIntent.getService(getApplicationContext(), 1, restartIntent, flags);
                }
                AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
                if (am != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 2500L, pi);
                    } else {
                        am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 2500L, pi);
                    }
                }
            } catch (Exception ignored) {}
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        isRunning = false;
        handler.removeCallbacks(tickRunnable);
        if (locationManager != null) {
            try { locationManager.removeUpdates(locationListener); } catch (Exception ignored) {}
        }
        executor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void showAlertNotification(String title, String body, int id) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return;
            }
        }
        Intent openIntent = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(this, id, openIntent, flags);

        Notification alert = new NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setContentIntent(pi)
                .build();

        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(id, alert);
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
        String msg = KICK_QUOTES[new Random().nextInt(KICK_QUOTES.length)];
        showAlertNotification("Pulse · Streak Boost", msg, ALERT_NOTIF_ID);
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
        } catch (Exception ignored) {}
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
                } catch (Exception ignored) {}
            }
        }
        return best;
    }

    private String resolveContactName(String phoneNumber) {
        if (phoneNumber == null || phoneNumber.trim().isEmpty()) return "Unknown";
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return "Unknown";
        }
        try {
            Uri uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(phoneNumber));
            try (Cursor c = getContentResolver().query(uri, new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String displayName = c.getString(0);
                    if (displayName != null && !displayName.trim().isEmpty()) return displayName.trim();
                }
            }
        } catch (Exception ignored) {}
        return "Unknown";
    }

    private JSONArray readLast2DaysCalls() {
        JSONArray arr = new JSONArray();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            return arr;
        }
        long twoDaysAgoMs = System.currentTimeMillis() - (2L * 24L * 60L * 60L * 1000L);
        String[] projection = new String[]{
                CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.TYPE,
                CallLog.Calls.DATE,
                CallLog.Calls.DURATION,
                CallLog.Calls.PHONE_ACCOUNT_COMPONENT_NAME
        };
        try (Cursor cursor = getContentResolver().query(
                CallLog.Calls.CONTENT_URI,
                projection,
                CallLog.Calls.DATE + " >= ?",
                new String[]{String.valueOf(twoDaysAgoMs)},
                CallLog.Calls.DATE + " DESC"
        )) {
            if (cursor != null) {
                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
                int count = 0;
                while (cursor.moveToNext() && count < 180) {
                    String number = cursor.getString(0);
                    String cachedName = cursor.getString(1);
                    int typeCode = cursor.getInt(2);
                    long dateMs = cursor.getLong(3);
                    long durationSec = cursor.getLong(4);
                    String acct = cursor.getString(5);

                    String finalName = (cachedName != null && !cachedName.trim().isEmpty())
                            ? cachedName.trim()
                            : resolveContactName(number);
                    String source = (acct != null && acct.toLowerCase(Locale.ROOT).contains("whatsapp")) ? "WhatsApp" : "SIM";

                    String direction = "Unknown";
                    if (typeCode == CallLog.Calls.INCOMING_TYPE) direction = "Incoming";
                    else if (typeCode == CallLog.Calls.OUTGOING_TYPE) direction = "Outgoing";
                    else if (typeCode == CallLog.Calls.MISSED_TYPE) direction = "Missed";
                    else if (typeCode == CallLog.Calls.REJECTED_TYPE) direction = "Rejected";

                    double mins = Math.round((durationSec / 60.0) * 100.0) / 100.0;

                    JSONObject item = new JSONObject();
                    item.put("phone", number != null ? number : "");
                    item.put("contactName", finalName);
                    item.put("source", source);
                    item.put("direction", direction);
                    item.put("durationSec", durationSec);
                    item.put("durationMin", mins);
                    item.put("loggedAt", sdf.format(new Date(dateMs)));
                    arr.put(item);
                    count++;
                }
            }
        } catch (Exception ignored) {}
        return arr;
    }

    private JSONArray readTodayAppUsage() {
        JSONArray arr = new JSONArray();
        try {
            UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
            if (usm == null) return arr;

            Calendar cal = Calendar.getInstance();
            cal.set(Calendar.HOUR_OF_DAY, 0);
            cal.set(Calendar.MINUTE, 0);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);
            long startMs = cal.getTimeInMillis();
            long endMs = System.currentTimeMillis();

            Map<String, UsageStats> statsMap = usm.queryAndAggregateUsageStats(startMs, endMs);
            if (statsMap == null || statsMap.isEmpty()) return arr;

            PackageManager pm = getPackageManager();
            for (Map.Entry<String, UsageStats> entry : statsMap.entrySet()) {
                String pkg = entry.getKey();
                UsageStats us = entry.getValue();
                if (us == null || pkg == null) continue;
                if (pkg.contains("systemui") || pkg.contains("launcher") || pkg.equals("android")) continue;

                long fgMs = us.getTotalTimeInForeground();
                if (fgMs < 30_000L) continue;

                String appName = pkg;
                try {
                    ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                    CharSequence lbl = pm.getApplicationLabel(ai);
                    if (lbl != null && lbl.length() > 0) appName = lbl.toString();
                } catch (Exception ignored) {}

                double mins = Math.round((fgMs / 60000.0) * 10.0) / 10.0;
                JSONObject obj = new JSONObject();
                obj.put("packageName", pkg);
                obj.put("appName", appName);
                obj.put("minutes", mins);
                arr.put(obj);
            }
        } catch (Exception ignored) {}
        return arr;
    }

    private void performTick() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        maybeSendTwoHourKick(prefs);

        String apiUrl = prefs.getString(KEY_API, DEFAULT_API);
        String token = prefs.getString(KEY_TOKEN, "");
        if (token == null || token.isEmpty() || apiUrl == null || apiUrl.isEmpty()) return;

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
                    JSONObject notif = d.optJSONObject("notif");
                    if (notif != null) {
                        String nId = notif.optString("id", "");
                        String lastId = prefs.getString(KEY_LAST_NOTIF_ID, "");
                        if (!nId.isEmpty() && !nId.equals(lastId)) {
                            prefs.edit().putString(KEY_LAST_NOTIF_ID, nId).apply();
                            showAlertNotification(
                                    notif.optString("title", "New Task Assigned"),
                                    notif.optString("body", "Open Pulse to view your task"),
                                    ALERT_NOTIF_ID + 1
                            );
                            JSONObject ackBody = new JSONObject();
                            ackBody.put("action", "ackNotification");
                            ackBody.put("token", token);
                            ackBody.put("notifId", nId);
                            postJsonWithResponse(apiUrl, ackBody.toString());
                        }
                    }
                }
            }
        } catch (Exception ignored) {}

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
            } catch (Exception ignored) {}
        }

        JSONArray calls = readLast2DaysCalls();
        JSONArray waCalls = PulseNotifListener.peekQueuedWhatsAppCalls(prefs);
        for (int i = 0; i < waCalls.length(); i++) {
            try { calls.put(waCalls.getJSONObject(i)); } catch (Exception ignored) {}
        }
        if (calls.length() > 0) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("calls", calls);
                payload.put("reqId", forceSyncNow ? "1" : "");

                JSONObject body = new JSONObject();
                body.put("action", "pushCallLogs");
                body.put("token", token);
                body.put("payload", payload);
                String res = postJsonWithResponse(apiUrl, body.toString());
                if (res != null && waCalls.length() > 0) {
                    PulseNotifListener.clearQueuedWhatsAppCalls(prefs);
                }
            } catch (Exception ignored) {}
        }

        JSONArray apps = readTodayAppUsage();
        if (apps.length() > 0) {
            try {
                String todayStr = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(new Date());
                JSONObject payload = new JSONObject();
                payload.put("dateStr", todayStr);
                payload.put("apps", apps);
                payload.put("reqId", forceSyncNow ? "1" : "");

                JSONObject body = new JSONObject();
                body.put("action", "pushAppUsage");
                body.put("token", token);
                body.put("payload", payload);
                postJsonWithResponse(apiUrl, body.toString());
            } catch (Exception ignored) {}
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
                if (redirectUrl != null) {
                    HttpURLConnection getConn = (HttpURLConnection) new URL(redirectUrl).openConnection();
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
        } catch (Exception ignored) {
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
        } catch (Exception ignored) {}
        return sb.toString();
    }

    private void createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager == null) return;

            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Pulse Workspace",
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Keeps daily tasks and reminders ready");
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);

            NotificationChannel alertChannel = new NotificationChannel(
                    ALERT_CHANNEL_ID,
                    "Pulse Task & Streak Alerts",
                    NotificationManager.IMPORTANCE_HIGH
            );
            alertChannel.setDescription("Instant task assignment and streak alerts");
            alertChannel.enableVibration(true);
            manager.createNotificationChannel(alertChannel);
        }
    }

    private Notification buildServiceNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent, flags);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Pulse")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(pi)
                .build();
    }
}
