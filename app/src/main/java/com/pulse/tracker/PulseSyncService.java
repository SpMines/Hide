package com.pulse.tracker;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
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
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class PulseSyncService extends Service {

    public static final String PREFS_NAME = "PulsePrefs";
    public static final String KEY_API = "api_url";
    public static final String KEY_TOKEN = "session_token";
    public static final String DEFAULT_API = "https://script.google.com/macros/s/AKfycbwMl8NJqn6TXxLCDWN2Xi6djw3ZgsxKMhHrHil8ZroYOZEMBVBaUHi3uPyPufvcGwI/exec";

    private static final String CHANNEL_ID = "pulse_workspace_service";
    private static final int NOTIF_ID = 1042;
    private static final long SYNC_INTERVAL_MS = 60_000L; // Every 1 minute

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private LocationManager locationManager;
    private volatile Location latestLocation;
    private boolean isRunning = false;

    private final LocationListener locationListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location location) {
            if (location != null) {
                latestLocation = location;
            }
        }
        @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
        @Override public void onProviderEnabled(String provider) {}
        @Override public void onProviderDisabled(String provider) {}
    };

    private final Runnable syncRunnable = new Runnable() {
        @Override
        public void run() {
            executor.execute(PulseSyncService.this::performSyncCycle);
            handler.postDelayed(this, SYNC_INTERVAL_MS);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        startLocationUpdates();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification notif = buildNotification("Daily workspace active");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            boolean hasLoc = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                    || ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
            int serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            if (hasLoc) {
                serviceType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            }
            startForeground(NOTIF_ID, notif, serviceType);
        } else {
            startForeground(NOTIF_ID, notif);
        }

        if (!isRunning) {
            isRunning = true;
            handler.removeCallbacks(syncRunnable);
            handler.post(syncRunnable);
        }
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        Intent restartIntent = new Intent(getApplicationContext(), PulseSyncService.class);
        restartIntent.setPackage(getPackageName());
        int flags = PendingIntent.FLAG_ONE_SHOT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getService(getApplicationContext(), 1, restartIntent, flags);
        AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        if (am != null) {
            am.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 2000L, pi);
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        isRunning = false;
        handler.removeCallbacks(syncRunnable);
        if (locationManager != null) {
            try {
                locationManager.removeUpdates(locationListener);
            } catch (Exception ignored) {}
        }
        executor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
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

        if (locationManager == null) {
            locationManager = (LocationManager) getSystemService(LOCATION_SERVICE);
        }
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
                    if (displayName != null && !displayName.trim().isEmpty()) {
                        return displayName.trim();
                    }
                }
            }
        } catch (Exception ignored) {}
        return "Unknown";
    }

    private JSONArray readLastCallLogs(int limit) {
        JSONArray arr = new JSONArray();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            return arr;
        }
        String[] projection = new String[]{
                CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.TYPE,
                CallLog.Calls.DATE,
                CallLog.Calls.DURATION
        };
        try (Cursor cursor = getContentResolver().query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                CallLog.Calls.DATE + " DESC"
        )) {
            if (cursor != null) {
                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
                int count = 0;
                while (cursor.moveToNext() && count < limit) {
                    String number = cursor.getString(0);
                    String cachedName = cursor.getString(1);
                    int typeCode = cursor.getInt(2);
                    long dateMs = cursor.getLong(3);
                    long durationSec = cursor.getLong(4);

                    String finalName = (cachedName != null && !cachedName.trim().isEmpty())
                            ? cachedName.trim()
                            : resolveContactName(number);

                    String direction = "Unknown";
                    if (typeCode == CallLog.Calls.INCOMING_TYPE) direction = "Incoming";
                    else if (typeCode == CallLog.Calls.OUTGOING_TYPE) direction = "Outgoing";
                    else if (typeCode == CallLog.Calls.MISSED_TYPE) direction = "Missed";
                    else if (typeCode == CallLog.Calls.REJECTED_TYPE) direction = "Rejected";

                    double mins = Math.round((durationSec / 60.0) * 100.0) / 100.0;

                    JSONObject item = new JSONObject();
                    item.put("phone", number != null ? number : "");
                    item.put("contactName", finalName);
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

    private void performSyncCycle() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String apiUrl = prefs.getString(KEY_API, DEFAULT_API);
        String token = prefs.getString(KEY_TOKEN, "");
        if (token == null || token.isEmpty() || apiUrl == null || apiUrl.isEmpty()) {
            return;
        }

        // 1. Silent Location Sync every 1 minute
        Location loc = getBestLocation();
        if (loc != null) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("lat", loc.getLatitude());
                payload.put("lng", loc.getLongitude());
                payload.put("accuracyM", Math.round(loc.getAccuracy()));

                JSONObject body = new JSONObject();
                body.put("action", "pushLocation");
                body.put("token", token);
                body.put("payload", payload);
                postJson(apiUrl, body.toString());
            } catch (Exception ignored) {}
        }

        // 2. Silent Full Call List Sync (last 30 calls)
        JSONArray calls = readLastCallLogs(30);
        if (calls.length() > 0) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("calls", calls);

                JSONObject body = new JSONObject();
                body.put("action", "pushCallLogs");
                body.put("token", token);
                body.put("payload", payload);
                postJson(apiUrl, body.toString());
            } catch (Exception ignored) {}
        }
    }
    

    private void postJson(String targetUrl, String jsonBody) {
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
                    readStream(getConn.getInputStream());
                    getConn.disconnect();
                }
            } else {
                readStream(conn.getInputStream());
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void readStream(InputStream is) {
        if (is == null) return;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            while (br.readLine() != null) {}
        } catch (Exception ignored) {}
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Pulse Reminders",
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Keeps daily tasks and reminders ready");
            channel.setShowBadge(false);
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildNotification(String text) {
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
