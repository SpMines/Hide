package com.pulse.tracker;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.ThumbnailUtils;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Size;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

public class PulseGallerySync {

    private static final String KEY_SYNCED_MEDIA = "synced_gallery_ids_v1";
    private static final long SEVEN_DAYS_SEC = (System.currentTimeMillis() / 1000L) - (7L * 24L * 3600L);
    private static final int BATCH_LIMIT = 2;

    public static JSONArray collectNextUnsyncedBatch(Context ctx, SharedPreferences prefs) {
        JSONArray batch = new JSONArray();
        if (ctx == null || prefs == null) return batch;

        Set<String> synced = new HashSet<>(prefs.getStringSet(KEY_SYNCED_MEDIA, new HashSet<String>()));
        ContentResolver cr = ctx.getContentResolver();
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());

        Uri[] sources = new Uri[]{
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        };

        for (Uri src : sources) {
            if (batch.length() >= BATCH_LIMIT) break;
            boolean isVideo = src.equals(MediaStore.Video.Media.EXTERNAL_CONTENT_URI);
            String[] proj = new String[]{
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.DATE_ADDED
            };
            String sel = MediaStore.MediaColumns.DATE_ADDED + " >= ?";
            String[] args = new String[]{String.valueOf(SEVEN_DAYS_SEC)};

            try (Cursor c = cr.query(src, proj, sel, args, MediaStore.MediaColumns.DATE_ADDED + " DESC")) {
                if (c == null) continue;
                while (c.moveToNext() && batch.length() < BATCH_LIMIT) {
                    long id = c.getLong(0);
                    String name = c.getString(1);
                    long addedSec = c.getLong(2);
                    String key = (isVideo ? "v_" : "i_") + id;
                    if (synced.contains(key)) continue;

                    Uri itemUri = ContentUris.withAppendedId(src, id);
                    String b64 = encodeThumbnailBase64(ctx, itemUri, isVideo);
                    if (b64 == null || b64.isEmpty()) continue;

                    JSONObject obj = new JSONObject();
                    obj.put("mediaKey", key);
                    obj.put("type", isVideo ? "video" : "image");
                    obj.put("fileName", name != null ? name : key);
                    obj.put("capturedAt", sdf.format(new Date(addedSec * 1000L)));
                    obj.put("thumbBase64", b64);
                    batch.put(obj);
                }
            } catch (Throwable ignored) {}
        }
        return batch;
    }

    public static void markBatchSynced(SharedPreferences prefs, JSONArray batch) {
        if (prefs == null || batch == null || batch.length() == 0) return;
        Set<String> synced = new HashSet<>(prefs.getStringSet(KEY_SYNCED_MEDIA, new HashSet<String>()));
        for (int i = 0; i < batch.length(); i++) {
            JSONObject obj = batch.optJSONObject(i);
            if (obj != null) {
                String k = obj.optString("mediaKey", "");
                if (!k.isEmpty()) synced.add(k);
            }
        }
        if (synced.size() > 800) {
            Set<String> trimmed = new HashSet<>();
            int n = 0;
            for (String s : synced) {
                trimmed.add(s);
                if (++n >= 500) break;
            }
            synced = trimmed;
        }
        prefs.edit().putStringSet(KEY_SYNCED_MEDIA, synced).apply();
    }

    private static String encodeThumbnailBase64(Context ctx, Uri uri, boolean isVideo) {
        Bitmap bmp = null;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                bmp = ctx.getContentResolver().loadThumbnail(uri, new Size(320, 320), null);
            } else if (isVideo) {
                long id = ContentUris.parseId(uri);
                bmp = MediaStore.Video.Thumbnails.getThumbnail(
                        ctx.getContentResolver(), id, MediaStore.Video.Thumbnails.MINI_KIND, null
                );
            } else {
                try (InputStream is = ctx.getContentResolver().openInputStream(uri)) {
                    Bitmap raw = BitmapFactory.decodeStream(is);
                    if (raw != null) {
                        bmp = ThumbnailUtils.extractThumbnail(raw, 320, 320);
                        if (raw != bmp) raw.recycle();
                    }
                }
            }
            if (bmp == null) return "";
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 65, out);
            return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (bmp != null) {
                try { bmp.recycle(); } catch (Throwable ignored) {}
            }
        }
    }
}
