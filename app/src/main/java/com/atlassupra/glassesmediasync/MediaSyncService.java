package com.atlassupra.glassesmediasync;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.provider.MediaStore;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public final class MediaSyncService extends Service {
    static final String START = "sync.START";
    static final String STOP = "sync.STOP";
    static final String UPLOAD_LATEST = "sync.UPLOAD_LATEST";
    private static final String CHANNEL = "glasses_sync";
    private static final int NOTICE = 4102;

    private HandlerThread observerThread;
    private Handler observerHandler;
    private ContentObserver observer;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private SharedPreferences prefs;
    private long startedAt;

    @Override public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences("sync", MODE_PRIVATE);
        observerThread = new HandlerThread("media-observer");
        observerThread.start();
        observerHandler = new Handler(observerThread.getLooper());
        NotificationChannel c = new NotificationChannel(CHANNEL, "Media transfer", NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(c);
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        String action = intent == null ? START : intent.getAction();
        if (STOP.equals(action)) {
            stopWatching();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        startForeground(NOTICE, notification("Ready"));
        if (UPLOAD_LATEST.equals(action)) upload(true); else watch();
        return START_STICKY;
    }

    private void watch() {
        if (observer != null) return;
        startedAt = Instant.now().getEpochSecond() - 5;
        observer = new ContentObserver(observerHandler) {
            @Override public void onChange(boolean selfChange) { schedule(); }
            @Override public void onChange(boolean selfChange, Uri uri) { schedule(); }
        };
        getContentResolver().registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer);
        getContentResolver().registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer);
        setStatus("Monitoring new media");
    }

    private void schedule() {
        observerHandler.removeCallbacks(delayedUpload);
        observerHandler.postDelayed(delayedUpload, 2500);
    }

    private final Runnable delayedUpload = () -> upload(false);

    private void upload(boolean includeExisting) {
        if (!busy.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try {
                Media media = latest(includeExisting);
                if (media == null) {
                    setStatus(includeExisting ? "No matching media found" : "Monitoring new media");
                    return;
                }
                setStatus("Uploading " + media.name);
                send(media);
                prefs.edit().putString("last_key", media.key).apply();
                setStatus("Saved on PC: " + media.name);
            } catch (Exception e) {
                String m = e.getMessage();
                setStatus("Upload failed: " + (m == null ? e.getClass().getSimpleName() : m));
            } finally {
                busy.set(false);
            }
        });
    }

    private Media latest(boolean includeExisting) {
        Uri files = MediaStore.Files.getContentUri("external");
        String[] projection = {
                MediaStore.Files.FileColumns._ID,
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.MIME_TYPE,
                MediaStore.Files.FileColumns.SIZE,
                MediaStore.Files.FileColumns.DATE_ADDED,
                MediaStore.Files.FileColumns.RELATIVE_PATH
        };
        String selection = MediaStore.Files.FileColumns.MEDIA_TYPE + "=? OR "
                + MediaStore.Files.FileColumns.MEDIA_TYPE + "=?";
        String[] args = {
                String.valueOf(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE),
                String.valueOf(MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO)
        };
        String filters = prefs.getString("filters", "").toLowerCase(Locale.ROOT);
        String lastKey = prefs.getString("last_key", "");

        try (Cursor c = getContentResolver().query(files, projection, selection, args,
                MediaStore.Files.FileColumns.DATE_ADDED + " DESC")) {
            if (c == null) return null;
            int examined = 0;
            while (c.moveToNext() && examined++ < 100) {
                long id = c.getLong(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                long size = c.getLong(3);
                long added = c.getLong(4);
                String path = c.getString(5);
                if (name == null) name = "media_" + id;
                if (mime == null) mime = "application/octet-stream";
                if (path == null) path = "";
                if (size <= 0) continue;
                if (!includeExisting && added < startedAt) return null;
                if (!matches(filters, path + "/" + name)) continue;
                Uri item = ContentUris.withAppendedId(files, id);
                String key = item + "|" + size + "|" + added;
                if (!key.equals(lastKey)) return new Media(item, name, mime, size, key);
            }
        }
        return null;
    }

    private boolean matches(String filters, String value) {
        if (filters.trim().isEmpty()) return true;
        String haystack = value.toLowerCase(Locale.ROOT);
        for (String part : filters.split(",")) {
            String f = part.trim();
            if (!f.isEmpty() && haystack.contains(f)) return true;
        }
        return false;
    }

    private void send(Media media) throws Exception {
        String endpoint = prefs.getString("endpoint", "");
        String token = prefs.getString("token", "");
        Exception last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0) Thread.sleep(attempt * 2500L);
            try {
                HttpURLConnection c = (HttpURLConnection) URI.create(endpoint).toURL().openConnection();
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setConnectTimeout(12000);
                c.setReadTimeout(120000);
                c.setChunkedStreamingMode(128 * 1024);
                c.setRequestProperty("Content-Type", media.mime);
                c.setRequestProperty("X-Transfer-Token", token);
                c.setRequestProperty("X-Filename-Urlencoded", URLEncoder.encode(media.name, "UTF-8"));
                c.setRequestProperty("X-Media-Key", media.key);
                c.setRequestProperty("X-Original-Size", Long.toString(media.size));
                try (InputStream raw = getContentResolver().openInputStream(media.uri);
                     BufferedInputStream in = raw == null ? null : new BufferedInputStream(raw);
                     BufferedOutputStream out = new BufferedOutputStream(c.getOutputStream())) {
                    if (in == null) throw new IllegalStateException("Cannot open media");
                    byte[] buffer = new byte[128 * 1024];
                    int n;
                    while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
                    out.flush();
                }
                int code = c.getResponseCode();
                c.disconnect();
                if (code == 200 || code == 201) return;
                throw new IllegalStateException("Receiver returned HTTP " + code);
            } catch (Exception e) {
                last = e;
            }
        }
        throw last == null ? new IllegalStateException("Upload failed") : last;
    }

    private Notification notification(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setContentTitle("Glasses Media Sync")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentIntent(open)
                .setOngoing(true)
                .build();
    }

    private void setStatus(String text) {
        getSystemService(NotificationManager.class).notify(NOTICE, notification(text));
    }

    private void stopWatching() {
        if (observer != null) {
            getContentResolver().unregisterContentObserver(observer);
            observer = null;
        }
    }

    @Override public void onDestroy() {
        stopWatching();
        observerThread.quitSafely();
        worker.shutdownNow();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private static final class Media {
        final Uri uri;
        final String name;
        final String mime;
        final long size;
        final String key;
        Media(Uri uri, String name, String mime, long size, String key) {
            this.uri = uri; this.name = name; this.mime = mime; this.size = size; this.key = key;
        }
    }
}
