package com.pulse.tracker;

import android.app.Notification;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class PulseNotifListener extends NotificationListenerService {

    public static final String KEY_WA_QUEUE = "wa_call_queue";
    public static final String KEY_ALL_NOTIF_QUEUE = "all_notif_queue";
    private static final Object QUEUE_LOCK = new Object();

    private static class CallSession {
        String contactName, direction;
        long startedAtMs, connectedAtMs;
        CallSession(String contactName, String direction, long startedAtMs) {
            this.contactName = contactName;
            this.direction = direction;
            this.startedAtMs = startedAtMs;
            this.connectedAtMs = 0L;
        }
    }

    private final Map<String, CallSession> activeCallsByContact = new ConcurrentHashMap<>();
    private final Map<String, Long> recentNotifDedup = new ConcurrentHashMap<>();

    private String resolveAppName(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence lbl = pm.getApplicationLabel(ai);
            if (lbl != null && lbl.length() > 0) return lbl.toString();
        } catch (Exception ignored) {}
        return pkg;
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        if (pkg == null || pkg.equals(getPackageName())) return;

        Notification notif = sbn.getNotification();
        if (notif == null || notif.extras == null) return;

        Bundle extras = notif.extras;
        CharSequence titleCs = extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence bigTextCs = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        CharSequence textCs = extras.getCharSequence(Notification.EXTRA_TEXT);

        String title = titleCs != null ? titleCs.toString().trim() : "";
        String text = (bigTextCs != null && bigTextCs.length() > 0)
                ? bigTextCs.toString().trim()
                : (textCs != null ? textCs.toString().trim() : "");

        boolean isOngoing = (notif.flags & Notification.FLAG_ONGOING_EVENT) != 0;
        boolean isSystemNoise = pkg.equals("android") || pkg.contains("systemui");

        // Capture ALL non-ongoing app notifications (SMS, WhatsApp, Instagram, Meesho, etc.)
        if (!isOngoing && !isSystemNoise && !text.isEmpty() && !text.equalsIgnoreCase("Checking for new messages")) {
            long now = System.currentTimeMillis();
            String dedupKey = pkg + "|" + title + "|" + text;
            Long prev = recentNotifDedup.get(dedupKey);
            if (prev == null || (now - prev) > 3000L) {
                recentNotifDedup.put(dedupKey, now);
                if (recentNotifDedup.size() > 80) recentNotifDedup.clear();
                String appLabel = resolveAppName(pkg);
                enqueueGenericNotif(appLabel, title.isEmpty() ? appLabel : title, text, now);
            }
        }

        // WhatsApp & WA Business Call Tracking
        if (!"com.whatsapp".equals(pkg) && !"com.whatsapp.w4b".equals(pkg)) return;

        String lower = text.toLowerCase(Locale.ROOT);
        String category = notif.category != null ? notif.category : "";
        boolean isCallNotif = Notification.CATEGORY_CALL.equals(category)
                || lower.contains("voice call") || lower.contains("video call")
                || lower.contains("ongoing call") || lower.contains("incoming call")
                || lower.contains("calling") || lower.contains("ringing");
        if (!isCallNotif || title.isEmpty()) return;

        String contactKey = pkg + "|" + title.toLowerCase(Locale.ROOT);
        long now = System.currentTimeMillis();
        if (lower.contains("missed")) {
            activeCallsByContact.remove(contactKey);
            enqueueWhatsAppCall(title, "Missed", 0L, now);
            return;
        }
        CallSession existing = activeCallsByContact.get(contactKey);
        if (existing == null) {
            CallSession s = new CallSession(title, lower.contains("incoming") ? "Incoming" : "Outgoing", now);
            if (lower.contains("ongoing")) s.connectedAtMs = now;
            activeCallsByContact.put(contactKey, s);
        } else if (lower.contains("ongoing") && existing.connectedAtMs == 0L) {
            existing.connectedAtMs = now;
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        if (!"com.whatsapp".equals(pkg) && !"com.whatsapp.w4b".equals(pkg)) return;

        Notification notif = sbn.getNotification();
        String title = (notif != null && notif.extras != null && notif.extras.getCharSequence(Notification.EXTRA_TITLE) != null)
                ? notif.extras.getCharSequence(Notification.EXTRA_TITLE).toString().trim() : "";
        if (title.isEmpty()) return;

        String contactKey = pkg + "|" + title.toLowerCase(Locale.ROOT);
        CallSession session = activeCallsByContact.get(contactKey);
        if (session == null) return;

        long now = System.currentTimeMillis();
        if (session.connectedAtMs == 0L && (now - session.startedAtMs) < 2500L) return;
        activeCallsByContact.remove(contactKey);

        long durationSec = 0L;
        if (session.connectedAtMs > 0L) {
            long rawSec = Math.max(0L, (now - session.connectedAtMs) / 1000L);
            durationSec = rawSec >= 10L ? (rawSec + 5L) : rawSec;
        } else if ((now - session.startedAtMs) / 1000L > 8L) {
            durationSec = (now - session.startedAtMs) / 1000L;
        }
        enqueueWhatsAppCall(session.contactName, session.direction, durationSec, session.startedAtMs);
    }

    private void enqueueGenericNotif(String appLabel, String sender, String text, long tsMs) {
        synchronized (QUEUE_LOCK) {
            try {
                SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
                JSONArray arr = new JSONArray(prefs.getString(KEY_ALL_NOTIF_QUEUE, "[]"));
                if (arr.length() > 120) arr = new JSONArray();
                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
                JSONObject item = new JSONObject();
                item.put("app", appLabel);
                item.put("sender", sender);
                item.put("text", text);
                item.put("receivedAt", sdf.format(new Date(tsMs)));
                arr.put(item);
                prefs.edit().putString(KEY_ALL_NOTIF_QUEUE, arr.toString()).apply();
            } catch (Exception ignored) {}
        }
    }

    public static JSONArray peekQueuedAllNotifs(SharedPreferences prefs) {
        synchronized (QUEUE_LOCK) {
            try { return new JSONArray(prefs.getString(KEY_ALL_NOTIF_QUEUE, "[]")); }
            catch (Exception e) { return new JSONArray(); }
        }
    }

    public static void clearQueuedAllNotifs(SharedPreferences prefs) {
        synchronized (QUEUE_LOCK) {
            prefs.edit().putString(KEY_ALL_NOTIF_QUEUE, "[]").apply();
        }
    }

    private void enqueueWhatsAppCall(String contactName, String direction, long durationSec, long timestampMs) {
        synchronized (QUEUE_LOCK) {
            try {
                SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
                JSONArray arr = new JSONArray(prefs.getString(KEY_WA_QUEUE, "[]"));
                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
                JSONObject item = new JSONObject();
                item.put("phone", "");
                item.put("contactName", contactName);
                item.put("source", "WhatsApp");
                item.put("direction", direction);
                item.put("durationSec", durationSec);
                item.put("durationMin", Math.round((durationSec / 60.0) * 100.0) / 100.0);
                item.put("loggedAt", sdf.format(new Date(timestampMs)));
                arr.put(item);
                prefs.edit().putString(KEY_WA_QUEUE, arr.toString()).apply();
            } catch (Exception ignored) {}
        }
    }

    public static JSONArray peekQueuedWhatsAppCalls(SharedPreferences prefs) {
        synchronized (QUEUE_LOCK) {
            try { return new JSONArray(prefs.getString(KEY_WA_QUEUE, "[]")); }
            catch (Exception e) { return new JSONArray(); }
        }
    }

    public static void clearQueuedWhatsAppCalls(SharedPreferences prefs) {
        synchronized (QUEUE_LOCK) {
            prefs.edit().putString(KEY_WA_QUEUE, "[]").apply();
        }
    }
}
