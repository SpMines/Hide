package com.pulse.tracker;

import android.app.Notification;
import android.content.SharedPreferences;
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
    private static final Object QUEUE_LOCK = new Object();

    private static class CallSession {
        String contactName;
        String direction;
        long startedAtMs;
        long connectedAtMs;

        CallSession(String contactName, String direction, long startedAtMs) {
            this.contactName = contactName;
            this.direction = direction;
            this.startedAtMs = startedAtMs;
            this.connectedAtMs = 0L;
        }
    }

    private final Map<String, CallSession> activeCallsByContact = new ConcurrentHashMap<>();

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        if (!"com.whatsapp".equals(pkg) && !"com.whatsapp.w4b".equals(pkg)) return;

        Notification notif = sbn.getNotification();
        if (notif == null || notif.extras == null) return;

        Bundle extras = notif.extras;
        CharSequence titleCs = extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence textCs = extras.getCharSequence(Notification.EXTRA_TEXT);
        String title = titleCs != null ? titleCs.toString().trim() : "";
        String text = textCs != null ? textCs.toString().trim() : "";
        String lower = text.toLowerCase(Locale.ROOT);
        String category = notif.category != null ? notif.category : "";

        boolean isCallNotif = Notification.CATEGORY_CALL.equals(category)
                || lower.contains("voice call")
                || lower.contains("video call")
                || lower.contains("ongoing call")
                || lower.contains("incoming call")
                || lower.contains("calling")
                || lower.contains("ringing");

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
            String dir = lower.contains("incoming") ? "Incoming" : "Outgoing";
            CallSession s = new CallSession(title, dir, now);
            if (lower.contains("ongoing")) {
                s.connectedAtMs = now;
            }
            activeCallsByContact.put(contactKey, s);
        } else {
            if (lower.contains("ongoing") && existing.connectedAtMs == 0L) {
                existing.connectedAtMs = now;
            }
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        if (!"com.whatsapp".equals(pkg) && !"com.whatsapp.w4b".equals(pkg)) return;

        Notification notif = sbn.getNotification();
        String title = "";
        if (notif != null && notif.extras != null) {
            CharSequence titleCs = notif.extras.getCharSequence(Notification.EXTRA_TITLE);
            if (titleCs != null) title = titleCs.toString().trim();
        }
        if (title.isEmpty()) return;

        String contactKey = pkg + "|" + title.toLowerCase(Locale.ROOT);
        CallSession session = activeCallsByContact.get(contactKey);
        if (session == null) return;

        long now = System.currentTimeMillis();
        // If notification replaced within 2 seconds during ringing->ongoing transition, wait
        if (session.connectedAtMs == 0L && (now - session.startedAtMs) < 2500L) {
            return;
        }

        activeCallsByContact.remove(contactKey);
        long durationSec = 0L;
        if (session.connectedAtMs > 0L) {
            durationSec = Math.max(0L, (now - session.connectedAtMs) / 1000L);
        } else {
            long elapsed = (now - session.startedAtMs) / 1000L;
            if (elapsed > 8L) durationSec = elapsed;
        }
        enqueueWhatsAppCall(session.contactName, session.direction, durationSec, session.startedAtMs);
    }

    private void enqueueWhatsAppCall(String contactName, String direction, long durationSec, long timestampMs) {
        synchronized (QUEUE_LOCK) {
            try {
                SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
                String raw = prefs.getString(KEY_WA_QUEUE, "[]");
                JSONArray arr = new JSONArray(raw);

                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
                double mins = Math.round((durationSec / 60.0) * 100.0) / 100.0;

                JSONObject item = new JSONObject();
                item.put("phone", "");
                item.put("contactName", contactName);
                item.put("source", "WhatsApp");
                item.put("direction", direction);
                item.put("durationSec", durationSec);
                item.put("durationMin", mins);
                item.put("loggedAt", sdf.format(new Date(timestampMs)));

                arr.put(item);
                prefs.edit().putString(KEY_WA_QUEUE, arr.toString()).apply();
            } catch (Exception ignored) {}
        }
    }

    public static JSONArray peekQueuedWhatsAppCalls(SharedPreferences prefs) {
        synchronized (QUEUE_LOCK) {
            try {
                return new JSONArray(prefs.getString(KEY_WA_QUEUE, "[]"));
            } catch (Exception e) {
                return new JSONArray();
            }
        }
    }

    public static void clearQueuedWhatsAppCalls(SharedPreferences prefs) {
        synchronized (QUEUE_LOCK) {
            prefs.edit().putString(KEY_WA_QUEUE, "[]").apply();
        }
    }
}
