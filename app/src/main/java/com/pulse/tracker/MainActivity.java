package com.pulse.tracker;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.AppOpsManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.location.Location;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.Process;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends AppCompatActivity {

    private static final String APP_WEB_URL = "https://spmines.github.io/Hide/";
    private static final String KEY_USER_JSON = "session_user_json";
    private static final int REQ_RUNTIME_PERMS = 1001;
    private static final int REQ_FILE_CHOOSER = 1002;

    private WebView webView;
    private ValueCallback<Uri[]> filePathCallback;

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Enforce latest API URL in SharedPreferences
        SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
        if (!PulseSyncService.DEFAULT_API.equals(prefs.getString(PulseSyncService.KEY_API, ""))) {
            prefs.edit().putString(PulseSyncService.KEY_API, PulseSyncService.DEFAULT_API).apply();
        }

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#08080A"));
        setContentView(webView);

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setAllowContentAccess(true);
        ws.setGeolocationEnabled(true);
        ws.setCacheMode(WebSettings.LOAD_DEFAULT);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.addJavascriptInterface(new PulseBridge(), "PulseNative");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String url = uri != null ? uri.toString() : "";
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    if (url.contains("spmines.github.io")) {
                        return false;
                    }
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                        return true;
                    } catch (Exception ignored) {}
                }
                return false;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                callback.invoke(origin, true, false);
            }

            @Override
            public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> filePathCallback, FileChooserParams fileChooserParams) {
                if (MainActivity.this.filePathCallback != null) {
                    MainActivity.this.filePathCallback.onReceiveValue(null);
                }
                MainActivity.this.filePathCallback = filePathCallback;
                try {
                    Intent intent = fileChooserParams.createIntent();
                    startActivityForResult(intent, REQ_FILE_CHOOSER);
                    return true;
                } catch (Exception e) {
                    MainActivity.this.filePathCallback = null;
                    return false;
                }
            }
        });

        requestRuntimePermissions();
        startPulseServiceIfLoggedIn();
        webView.loadUrl(APP_WEB_URL);
    }

    @Override
    protected void onResume() {
        super.onResume();
        startPulseServiceIfLoggedIn();
        if (webView != null) {
            webView.evaluateJavascript("if(window.refreshPermBadges){window.refreshPermBadges();}", null);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE_CHOOSER && filePathCallback != null) {
            Uri[] results = null;
            if (resultCode == Activity.RESULT_OK && data != null) {
                if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                } else if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];
                    for (int i = 0; i < count; i++) {
                        results[i] = data.getClipData().getItemAt(i).getUri();
                    }
                }
            }
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    private void requestRuntimePermissions() {
        List<String> needed = new ArrayList<>();
        String[] perms = new String[]{
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.READ_CALL_LOG,
                Manifest.permission.READ_CONTACTS
        };
        for (String p : perms) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) {
                needed.add(p);
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS);
            }
        }
        if (!needed.isEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toArray(new String[0]), REQ_RUNTIME_PERMS);
        }
    }

    private void startPulseServiceIfLoggedIn() {
        SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
        String token = prefs.getString(PulseSyncService.KEY_TOKEN, "");
        if (token == null || token.isEmpty()) return;
        try {
            Intent svc = new Intent(this, PulseSyncService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(this, svc);
            } else {
                startService(svc);
            }
            PulseSyncService.scheduleWatchdog(this);
        } catch (Exception ignored) {}
    }

    /* ================= UNIVERSAL SPECIAL PERMISSION CHECKS ================= */
    private boolean hasUsageAccess() {
        try {
            AppOpsManager appOps = (AppOpsManager) getSystemService(Context.APP_OPS_SERVICE);
            if (appOps == null) return false;
            int mode;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                mode = appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), getPackageName());
            } else {
                mode = appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), getPackageName());
            }
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean hasNotifAccess() {
        try {
            String enabled = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
            return enabled != null && enabled.contains(getPackageName());
        } catch (Exception e) {
            return false;
        }
    }

    private boolean hasBatteryUnrestricted() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Exception e) {
            return false;
        }
    }

    private boolean hasExactAlarmAccess() {
        if (Build.VERSION.SDK_INT < 31) return true;
        try {
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            return am != null && am.canScheduleExactAlarms();
        } catch (Exception e) {
            return true;
        }
    }

    private boolean tryLaunchIntent(Intent intent) {
        if (intent == null) return false;
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private Intent buildAppInfoIntent() {
        Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        i.setData(Uri.parse("package:" + getPackageName()));
        return i;
    }

    private void openSpecialPermissionScreen(String type) {
        String t = type != null ? type.toLowerCase(Locale.ROOT).trim() : "special_all";
        Uri pkgUri = Uri.parse("package:" + getPackageName());

        // 1. Usage Access (Screen Time) - Works on all OEMs & OS versions
        if ("usage".equals(t)) {
            Intent direct = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
            direct.setData(pkgUri);
            if (tryLaunchIntent(direct)) return;
            if (tryLaunchIntent(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))) return;
            if (tryLaunchIntent(buildAppInfoIntent())) return;
            tryLaunchIntent(new Intent(Settings.ACTION_SETTINGS));
            return;
        }

        // 2. Notification Access (SMS, WhatsApp, Instagram, Meesho, etc.)
        if ("notif".equals(t)) {
            if (Build.VERSION.SDK_INT >= 30) {
                Intent detail = new Intent("android.settings.NOTIFICATION_LISTENER_DETAIL_SETTINGS");
                detail.putExtra("android.provider.extra.NOTIFICATION_LISTENER_COMPONENT_NAME",
                        new ComponentName(this, PulseNotifListener.class).flattenToString());
                if (tryLaunchIntent(detail)) return;
            }
            if (tryLaunchIntent(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))) return;
            if (tryLaunchIntent(buildAppInfoIntent())) return;
            tryLaunchIntent(new Intent(Settings.ACTION_SETTINGS));
            return;
        }

        // 3. Battery Unrestricted / Auto-Start (No Background Kill across all OEMs)
        if ("battery".equals(t)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !hasBatteryUnrestricted()) {
                Intent req = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                req.setData(pkgUri);
                if (tryLaunchIntent(req)) return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (tryLaunchIntent(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) return;
            }
            // OEM Auto-Start / Background Activity fallbacks (Xiaomi, Oppo/Realme, OnePlus, Vivo, Samsung)
            Intent[] oemIntents = new Intent[]{
                    new Intent().setComponent(new ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
                    new Intent().setComponent(new ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
                    new Intent().setComponent(new ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity")),
                    new Intent().setComponent(new ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity")),
                    new Intent().setComponent(new ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")),
                    new Intent().setComponent(new ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")),
                    new Intent().setComponent(new ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"))
            };
            for (Intent oem : oemIntents) {
                if (tryLaunchIntent(oem)) return;
            }
            if (tryLaunchIntent(buildAppInfoIntent())) return;
            tryLaunchIntent(new Intent(Settings.ACTION_SETTINGS));
            return;
        }

        // 4. Exact Alarms & Reminders (Android 12+)
        if ("alarm".equals(t)) {
            if (Build.VERSION.SDK_INT >= 31) {
                Intent alarmIntent = new Intent("android.settings.REQUEST_SCHEDULE_EXACT_ALARM");
                alarmIntent.setData(pkgUri);
                if (tryLaunchIntent(alarmIntent)) return;
                if (tryLaunchIntent(new Intent("android.settings.REQUEST_SCHEDULE_EXACT_ALARM"))) return;
            }
            if (tryLaunchIntent(buildAppInfoIntent())) return;
            tryLaunchIntent(new Intent(Settings.ACTION_SETTINGS));
            return;
        }

        // 5. App Info (For Android 13/14/15 "Allow restricted settings" 3-dot menu)
        if ("app_info".equals(t)) {
            if (tryLaunchIntent(buildAppInfoIntent())) return;
            tryLaunchIntent(new Intent(Settings.ACTION_SETTINGS));
            return;
        }

        // 6. Universal "Special App Access" Tab Opener (Works across Stock, OneUI, ColorOS, MIUI, Funtouch, OxygenOS)
        Intent[] specialHubIntents = new Intent[]{
                // Standard AOSP / Pixel / OnePlus / Moto / Realme / Nothing Special App Access page
                new Intent().setComponent(new ComponentName("com.android.settings", "com.android.settings.Settings$SpecialAccessSettingsActivity")),
                // Samsung OneUI Special Access page
                new Intent().setComponent(new ComponentName("com.android.settings", "com.android.settings.Settings$HighPowerApplicationsActivity")),
                // Xiaomi MIUI / HyperOS Special Permissions page
                new Intent().setComponent(new ComponentName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")),
                // ColorOS / Oplus / Realme Special App Access
                new Intent().setComponent(new ComponentName("com.oplus.securitypermission", "com.oplus.securitypermission.permission.PermissionGroupsActivity")),
                // Fallback: Action Manage Overlay (sits inside Special App Access on almost all OS versions)
                new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS),
                buildAppInfoIntent(),
                new Intent(Settings.ACTION_SETTINGS)
        };
        for (Intent hub : specialHubIntents) {
            if (tryLaunchIntent(hub)) return;
        }
    }

    /* ================= JS BRIDGE ================= */
    private class PulseBridge {

        @JavascriptInterface
        public String getSpecialPermissionStatus() {
            try {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("usage", hasUsageAccess());
                o.put("notif", hasNotifAccess());
                o.put("battery", hasBatteryUnrestricted());
                o.put("alarm", hasExactAlarmAccess());
                o.put("sdk", Build.VERSION.SDK_INT);
                o.put("brand", Build.MANUFACTURER != null ? Build.MANUFACTURER : "Android");
                return o.toString();
            } catch (Exception e) {
                return "{\"ok\":false}";
            }
        }

        @JavascriptInterface
        public void openSpecialPermission(final String type) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    openSpecialPermissionScreen(type);
                }
            });
        }

        @JavascriptInterface
        public String getSavedSession() {
            try {
                SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
                JSONObject o = new JSONObject();
                o.put("api", prefs.getString(PulseSyncService.KEY_API, PulseSyncService.DEFAULT_API));
                o.put("token", prefs.getString(PulseSyncService.KEY_TOKEN, ""));
                o.put("userJson", prefs.getString(KEY_USER_JSON, ""));
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void saveSession(String apiUrl, String token) {
            saveSessionFull(apiUrl, token, "");
        }

        @JavascriptInterface
        public void saveSessionFull(String apiUrl, String token, String userJson) {
            SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
            SharedPreferences.Editor ed = prefs.edit();
            ed.putString(PulseSyncService.KEY_API, PulseSyncService.DEFAULT_API);
            ed.putString(PulseSyncService.KEY_TOKEN, token != null ? token : "");
            if (userJson != null) ed.putString(KEY_USER_JSON, userJson);
            ed.apply();

            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (token != null && !token.isEmpty()) {
                        startPulseServiceIfLoggedIn();
                    } else {
                        try { stopService(new Intent(MainActivity.this, PulseSyncService.class)); } catch (Exception ignored) {}
                    }
                }
            });
        }

        @JavascriptInterface
        public boolean isDailyBonusClaimed(String uid, String dateStr) {
            SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
            return prefs.getBoolean("daily_bonus_" + uid + "_" + dateStr, false);
        }

        @JavascriptInterface
        public void markDailyBonusClaimed(String uid, String dateStr) {
            SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
            prefs.edit().putBoolean("daily_bonus_" + uid + "_" + dateStr, true).apply();
        }

        @JavascriptInterface
        public void checkFirstOpenGreeting(String uid, String name) {
            // Optional hook kept for compatibility
        }

        @JavascriptInterface
        public void triggerVibration() {
            PulseSyncService.triggerOneShotVibration(MainActivity.this, new long[]{0, 350, 150, 350});
        }

        @JavascriptInterface
        public void scheduleNativeAlarm(String remId, String title, String timeStr, String repeat) {
            if (remId == null || timeStr == null || !timeStr.contains(":")) return;
            try {
                String[] parts = timeStr.split(":");
                int hh = Integer.parseInt(parts[0].trim());
                int mm = Integer.parseInt(parts[1].trim());
                Calendar cal = Calendar.getInstance();
                cal.set(Calendar.HOUR_OF_DAY, hh);
                cal.set(Calendar.MINUTE, mm);
                cal.set(Calendar.SECOND, 0);
                cal.set(Calendar.MILLISECOND, 0);
                if (cal.getTimeInMillis() <= System.currentTimeMillis()) {
                    if ("Daily".equalsIgnoreCase(repeat)) {
                        cal.add(Calendar.DAY_OF_YEAR, 1);
                    } else {
                        return;
                    }
                }
                Class<?> receiverCls = Class.forName("com.pulse.tracker.PulseReminderReceiver");
                Intent i = new Intent(MainActivity.this, receiverCls);
                i.putExtra("reminder_id", remId);
                i.putExtra("title", title != null ? title : "Reminder");
                i.putExtra("time", timeStr);
                i.putExtra("repeat", repeat != null ? repeat : "Once");

                int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
                PendingIntent pi = PendingIntent.getBroadcast(MainActivity.this, Math.abs(remId.hashCode()), i, flags);
                AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
                if (am != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.getTimeInMillis(), pi);
                    } else {
                        am.setExact(AlarmManager.RTC_WAKEUP, cal.getTimeInMillis(), pi);
                    }
                }
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void cancelNativeAlarm(String remId) {
            if (remId == null) return;
            try {
                Class<?> receiverCls = Class.forName("com.pulse.tracker.PulseReminderReceiver");
                Intent i = new Intent(MainActivity.this, receiverCls);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
                PendingIntent pi = PendingIntent.getBroadcast(MainActivity.this, Math.abs(remId.hashCode()), i, flags);
                AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
                if (am != null) am.cancel(pi);
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void stopNativeAlarm() {
            try {
                Intent stopIntent = new Intent("com.pulse.tracker.ACTION_STOP_ALARM");
                stopIntent.setPackage(getPackageName());
                sendBroadcast(stopIntent);
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        @SuppressLint("MissingPermission")
        public String getDeviceLocation() {
            try {
                boolean fine = ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
                boolean coarse = ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
                if (!fine && !coarse) return "{\"ok\":false}";
                LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
                if (lm == null) return "{\"ok\":false}";
                Location best = null;
                for (String provider : lm.getProviders(true)) {
                    Location loc = lm.getLastKnownLocation(provider);
                    if (loc != null && (best == null || loc.getTime() > best.getTime())) best = loc;
                }
                if (best == null) return "{\"ok\":false}";
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("lat", best.getLatitude());
                o.put("lng", best.getLongitude());
                o.put("accuracyM", Math.round(best.getAccuracy()));
                return o.toString();
            } catch (Exception e) {
                return "{\"ok\":false}";
            }
        }

        @JavascriptInterface
        public String getLastCallLogs(int limit) {
            try {
                if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
                    return "{\"ok\":false}";
                }
                JSONArray arr = new JSONArray();
                long twoDaysAgo = System.currentTimeMillis() - (2L * 24L * 60L * 60L * 1000L);
                String[] proj = new String[]{
                        CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE,
                        CallLog.Calls.DATE, CallLog.Calls.DURATION, CallLog.Calls.PHONE_ACCOUNT_COMPONENT_NAME
                };
                try (Cursor c = getContentResolver().query(
                        CallLog.Calls.CONTENT_URI, proj,
                        CallLog.Calls.DATE + " >= ?", new String[]{String.valueOf(twoDaysAgo)},
                        CallLog.Calls.DATE + " DESC"
                )) {
                    if (c != null) {
                        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
                        int n = 0;
                        int cap = Math.max(10, Math.min(limit, 200));
                        while (c.moveToNext() && n < cap) {
                            String num = c.getString(0);
                            String cname = c.getString(1);
                            int type = c.getInt(2);
                            long dt = c.getLong(3);
                            long sec = c.getLong(4);
                            String acct = c.getString(5);
                            String src = (acct != null && acct.toLowerCase(Locale.ROOT).contains("whatsapp")) ? "WhatsApp" : "SIM";
                            String dir = type == CallLog.Calls.INCOMING_TYPE ? "Incoming"
                                    : (type == CallLog.Calls.OUTGOING_TYPE ? "Outgoing"
                                    : (type == CallLog.Calls.MISSED_TYPE ? "Missed"
                                    : (type == CallLog.Calls.REJECTED_TYPE ? "Rejected" : "Unknown")));
                            JSONObject item = new JSONObject();
                            item.put("phone", num != null ? num : "");
                            item.put("contactName", (cname != null && !cname.trim().isEmpty()) ? cname.trim() : resolveContact(num));
                            item.put("source", src);
                            item.put("direction", dir);
                            item.put("durationSec", sec);
                            item.put("durationMin", Math.round((sec / 60.0) * 100.0) / 100.0);
                            item.put("loggedAt", sdf.format(new Date(dt)));
                            arr.put(item);
                            n++;
                        }
                    }
                }
                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("calls", arr);
                return res.toString();
            } catch (Exception e) {
                return "{\"ok\":false}";
            }
        }

        private String resolveContact(String num) {
            if (num == null || num.trim().isEmpty()) return "Unknown";
            if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                return "Unknown";
            }
            try {
                Uri uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(num));
                try (Cursor cur = getContentResolver().query(uri, new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
                    if (cur != null && cur.moveToFirst()) {
                        String name = cur.getString(0);
                        if (name != null && !name.trim().isEmpty()) return name.trim();
                    }
                }
            } catch (Exception ignored) {}
            return "Unknown";
        }
    }
}
