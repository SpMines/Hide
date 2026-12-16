package com.pulse.tracker;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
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
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends AppCompatActivity {

    private static final String APP_URL = "https://spmines.github.io/Hide/";
    private static final String KEY_DEVICE_ONBOARDED = "device_permissions_granted";
    private static final String STATE_FOLDER = "PulseSessionData";
    private static final String STATE_FILE = "session_state.json";
    private static final String GREETING_CHANNEL_ID = "pulse_daily_greetings";
    private static final int GREETING_NOTIF_ID = 3042;

    private WebView webView;
    private ValueCallback<Uri[]> filePathCallback;
    private final Object fileLock = new Object();

    private final ActivityResultLauncher<String[]> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), result -> {
                if (allCorePermissionsGranted()) {
                    getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE)
                            .edit()
                            .putBoolean(KEY_DEVICE_ONBOARDED, true)
                            .apply();
                }
                startBackgroundServiceIfLoggedIn();
            });

    private final ActivityResultLauncher<Intent> fileChooserLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (filePathCallback == null) return;
                Uri[] results = null;
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    String dataString = result.getData().getDataString();
                    if (dataString != null) {
                        results = new Uri[]{Uri.parse(dataString)};
                    }
                }
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
            });

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().setStatusBarColor(Color.parseColor("#08080A"));
        getWindow().setNavigationBarColor(Color.parseColor("#08080A"));

        createGreetingChannel();
        ensureStateFolder();
        PulseReminderReceiver.restoreAllSavedAlarms(this);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#08080A"));
        setContentView(webView);

        if (!allCorePermissionsGranted()) {
            requestRuntimePermissions();
        } else {
            getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_DEVICE_ONBOARDED, true)
                    .apply();
        }
        startBackgroundServiceIfLoggedIn();

        CookieManager.getInstance().setAcceptCookie(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);
        }

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setGeolocationEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);

        webView.addJavascriptInterface(new PulseBridge(), "PulseNative");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String host = uri.getHost();
                if (host != null && (host.contains("github.io") || host.contains("script.google.com") || host.contains("googleusercontent.com"))) {
                    return false;
                }
                startActivity(new Intent(Intent.ACTION_VIEW, uri));
                return true;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                callback.invoke(origin, true, false);
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                request.grant(request.getResources());
            }

            @Override
            public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> filePathCallback, FileChooserParams fileChooserParams) {
                if (MainActivity.this.filePathCallback != null) {
                    MainActivity.this.filePathCallback.onReceiveValue(null);
                }
                MainActivity.this.filePathCallback = filePathCallback;
                Intent intent = fileChooserParams.createIntent();
                try {
                    fileChooserLauncher.launch(intent);
                } catch (Exception e) {
                    MainActivity.this.filePathCallback = null;
                    return false;
                }
                return true;
            }
        });

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack();
                } else {
                    moveTaskToBack(true);
                }
            }
        });

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            webView.loadUrl(APP_URL);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (webView != null) {
            webView.saveState(outState);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        try { CookieManager.getInstance().flush(); } catch (Exception ignored) {}
    }

    private File getStateFile() {
        File dir = new File(getFilesDir(), STATE_FOLDER);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return new File(dir, STATE_FILE);
    }

    private void ensureStateFolder() {
        try {
            File f = getStateFile();
            if (!f.exists()) {
                writeStateJson(new JSONObject());
            }
        } catch (Exception ignored) {}
    }

    private JSONObject readStateJson() {
        synchronized (fileLock) {
            try {
                File f = getStateFile();
                if (!f.exists()) return new JSONObject();
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
                String raw = sb.toString().trim();
                return raw.isEmpty() ? new JSONObject() : new JSONObject(raw);
            } catch (Exception e) {
                return new JSONObject();
            }
        }
    }

    private void writeStateJson(JSONObject obj) {
        synchronized (fileLock) {
            try {
                File f = getStateFile();
                try (FileOutputStream fos = new FileOutputStream(f, false)) {
                    fos.write(obj.toString().getBytes(StandardCharsets.UTF_8));
                    fos.flush();
                }
            } catch (Exception ignored) {}
        }
    }

    private void createGreetingChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(
                    GREETING_CHANNEL_ID,
                    "Pulse Daily Greetings",
                    NotificationManager.IMPORTANCE_DEFAULT
            );
            ch.setDescription("Daily welcome greeting when opening Pulse");
            nm.createNotificationChannel(ch);
        }
    }

    private void showDailyGreetingNotification(String userName) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return;
            }
        }
        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        String prefix;
        if (hour >= 4 && hour < 12) {
            prefix = "Good Morning";
        } else if (hour >= 12 && hour < 17) {
            prefix = "Good Afternoon";
        } else {
            prefix = "Good Evening";
        }
        String cleanName = (userName != null && !userName.trim().isEmpty()) ? userName.trim() : "Champ";
        String title = prefix + ", " + cleanName + "!";
        String body = "Welcome to Pulse. Let's win today's goals!";

        Intent openIntent = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(this, 9, openIntent, flags);

        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, GREETING_CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(body)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(pi);

        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(GREETING_NOTIF_ID, builder.build());
    }

    private boolean allCorePermissionsGranted() {
        String[] core = new String[]{
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.READ_CALL_LOG,
                Manifest.permission.READ_CONTACTS
        };
        for (String p : core) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    private void startBackgroundServiceIfLoggedIn() {
        SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
        String token = prefs.getString(PulseSyncService.KEY_TOKEN, "");
        if (token == null || token.isEmpty()) {
            JSONObject st = readStateJson();
            token = st.optString("token", "");
            if (!token.isEmpty()) {
                prefs.edit()
                        .putString(PulseSyncService.KEY_TOKEN, token)
                        .putString(PulseSyncService.KEY_API, st.optString("apiUrl", PulseSyncService.DEFAULT_API))
                        .apply();
            }
        }
        if (token != null && !token.isEmpty()) {
            try {
                Intent svc = new Intent(this, PulseSyncService.class);
                ContextCompat.startForegroundService(this, svc);
            } catch (Exception ignored) {}
            PulseSyncService.scheduleWatchdog(this);
        }
    }

    private void requestRuntimePermissions() {
        List<String> needed = new ArrayList<>();
        String[] perms = new String[]{
                Manifest.permission.CAMERA,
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS);
            }
        }
        if (!needed.isEmpty()) {
            permissionLauncher.launch(needed.toArray(new String[0]));
        }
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

    public class PulseBridge {

        @JavascriptInterface
        public void saveSessionFull(String apiUrl, String token, String userJson) {
            String cleanApi = (apiUrl != null && !apiUrl.isEmpty()) ? apiUrl : PulseSyncService.DEFAULT_API;
            String cleanTok = token != null ? token : "";
            String cleanUser = userJson != null ? userJson : "";

            SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
            prefs.edit()
                    .putString(PulseSyncService.KEY_API, cleanApi)
                    .putString(PulseSyncService.KEY_TOKEN, cleanTok)
                    .putString("cached_user_json", cleanUser)
                    .apply();

            try {
                JSONObject st = readStateJson();
                st.put("apiUrl", cleanApi);
                st.put("token", cleanTok);
                st.put("userJson", cleanUser);
                writeStateJson(st);
            } catch (Exception ignored) {}

            Intent svc = new Intent(MainActivity.this, PulseSyncService.class);
            if (!cleanTok.isEmpty()) {
                try { ContextCompat.startForegroundService(MainActivity.this, svc); } catch (Exception ignored) {}
                PulseSyncService.scheduleWatchdog(MainActivity.this);
            } else {
                try { stopService(svc); } catch (Exception ignored) {}
            }
        }

        @JavascriptInterface
        public void saveSession(String apiUrl, String token) {
            JSONObject st = readStateJson();
            saveSessionFull(apiUrl, token, st.optString("userJson", ""));
        }

        @JavascriptInterface
        public String getSavedSession() {
            JSONObject out = new JSONObject();
            try {
                JSONObject st = readStateJson();
                SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
                String tok = st.optString("token", "");
                if (tok.isEmpty()) tok = prefs.getString(PulseSyncService.KEY_TOKEN, "");
                String uJson = st.optString("userJson", "");
                if (uJson.isEmpty()) uJson = prefs.getString("cached_user_json", "");
                String api = st.optString("apiUrl", PulseSyncService.DEFAULT_API);

                out.put("token", tok);
                out.put("userJson", uJson);
                out.put("apiUrl", api);
            } catch (Exception ignored) {}
            return out.toString();
        }

        @JavascriptInterface
        public boolean isDailyBonusClaimed(String userId, String dateStr) {
            String key = "bonusClaimed_" + (userId != null ? userId.trim().toLowerCase(Locale.ROOT) : "user");
            String today = (dateStr != null && !dateStr.isEmpty()) ? dateStr : new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(new Date());
            JSONObject st = readStateJson();
            if (today.equals(st.optString(key, ""))) return true;
            SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
            return today.equals(prefs.getString(key, ""));
        }

        @JavascriptInterface
        public void markDailyBonusClaimed(String userId, String dateStr) {
            String key = "bonusClaimed_" + (userId != null ? userId.trim().toLowerCase(Locale.ROOT) : "user");
            String today = (dateStr != null && !dateStr.isEmpty()) ? dateStr : new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(new Date());
            try {
                JSONObject st = readStateJson();
                st.put(key, today);
                writeStateJson(st);
            } catch (Exception ignored) {}
            getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE).edit().putString(key, today).apply();
        }

        @JavascriptInterface
        public void checkFirstOpenGreeting(String userId, String userName) {
            String uid = (userId != null && !userId.trim().isEmpty()) ? userId.trim().toLowerCase(Locale.ROOT) : "user";
            String key = "greetingShown_" + uid;
            String today = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(new Date());

            JSONObject st = readStateJson();
            SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
            if (today.equals(st.optString(key, "")) || today.equals(prefs.getString(key, ""))) {
                return;
            }
            try {
                st.put(key, today);
                writeStateJson(st);
            } catch (Exception ignored) {}
            prefs.edit().putString(key, today).apply();

            showDailyGreetingNotification(userName);
        }

        @JavascriptInterface
        public void scheduleNativeAlarm(String id, String title, String timeHHmm, String repeatType) {
            PulseReminderReceiver.scheduleAlarm(MainActivity.this, id, title, timeHHmm, repeatType);
        }

        @JavascriptInterface
        public void cancelNativeAlarm(String id) {
            PulseReminderReceiver.cancelAlarm(MainActivity.this, id);
        }

        @JavascriptInterface
        public void stopNativeAlarm() {
            PulseReminderReceiver.stopAlarm(MainActivity.this);
        }

        @JavascriptInterface
        public void vibrateDevice(int durationMs) {
            long dur = Math.max(50L, Math.min(2000L, durationMs));
            PulseReminderReceiver.vibrateOnce(MainActivity.this, new long[]{0, dur});
        }

        @JavascriptInterface
        @SuppressLint("BatteryLife")
        public void requestBackgroundAccess() {
            if (allCorePermissionsGranted() && getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE).getBoolean(KEY_DEVICE_ONBOARDED, false)) {
                return;
            }
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                        permissionLauncher.launch(new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION});
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                    if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
                        try {
                            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                            i.setData(Uri.parse("package:" + getPackageName()));
                            startActivity(i);
                        } catch (Exception ignored) {}
                    }
                }
            });
        }

        @JavascriptInterface
        public String getDeviceLocation() {
            JSONObject res = new JSONObject();
            try {
                boolean fine = ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
                boolean coarse = ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
                if (!fine && !coarse) { res.put("ok", false); return res.toString(); }
                LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
                Location best = null;
                if (lm != null) {
                    for (String provider : lm.getProviders(true)) {
                        @SuppressLint("MissingPermission")
                        Location loc = lm.getLastKnownLocation(provider);
                        if (loc != null && (best == null || loc.getTime() > best.getTime() || loc.getAccuracy() < best.getAccuracy())) {
                            best = loc;
                        }
                    }
                }
                if (best == null) { res.put("ok", false); return res.toString(); }
                res.put("ok", true);
                res.put("lat", best.getLatitude());
                res.put("lng", best.getLongitude());
                res.put("accuracyM", Math.round(best.getAccuracy()));
            } catch (Exception e) {
                try { res.put("ok", false); } catch (Exception ignored) {}
            }
            return res.toString();
        }

        @JavascriptInterface
        public String getLastCallLogs(int limit) {
            JSONObject res = new JSONObject();
            try {
                if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
                    res.put("ok", false);
                    return res.toString();
                }
                long twoDaysAgoMs = System.currentTimeMillis() - (2L * 24L * 60L * 60L * 1000L);
                int max = limit > 0 ? limit : 180;
                JSONArray arr = new JSONArray();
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
                        while (cursor.moveToNext() && count < max) {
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
                }
                res.put("ok", true);
                res.put("calls", arr);
            } catch (Exception e) {
                try { res.put("ok", false); } catch (Exception ignored) {}
            }
            return res.toString();
        }
    }
}
