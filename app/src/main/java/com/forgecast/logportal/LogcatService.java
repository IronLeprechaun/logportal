package com.forgecast.logportal;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.core.app.NotificationCompat;

public class LogcatService extends Service {
    private static final String CHANNEL_ID = "logportal_service";
    private static final int NOTIFICATION_ID = 1;
    static final int PORT = 9191;
    private static final long PURGE_INTERVAL_MS = 60 * 60 * 1000; // hourly
    private static final long HEARTBEAT_INTERVAL_MS = 5 * 60 * 1000; // every 5 min

    public static final String HEARTBEAT_PREFS = "logportal_runtime";
    public static final String HEARTBEAT_KEY = "last_heartbeat_ms";

    // Static refs so MainActivity can read state directly
    static volatile boolean running = false;
    static LogDatabase db;
    static LogcatReader reader;
    static ConfigStore configStore;

    private LogServer server;
    private Handler handler;

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        handler = new Handler(Looper.getMainLooper());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (running) return START_STICKY;

        db = new LogDatabase(this);
        configStore = new ConfigStore(this, db);
        reader = new LogcatReader(this, db, configStore);
        server = new LogServer(PORT, db, reader, configStore);

        startForeground(NOTIFICATION_ID, buildNotification(0));

        try {
            server.start();
        } catch (Exception e) {
            stopSelf();
            return START_NOT_STICKY;
        }

        // Capture is config-driven — start() is a no-op if no configs are enabled.
        reader.start(false);
        running = true;

        // Update notification every 5s
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (!running) return;
                updateNotification();
                handler.postDelayed(this, 5000);
            }
        });

        // Restart logcat runners that died (logd restart, killed child, read error)
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!running) return;
                reader.checkRunners(System.currentTimeMillis());
                handler.postDelayed(this, RunnerWatchdog.CHECK_INTERVAL_MS);
            }
        }, RunnerWatchdog.CHECK_INTERVAL_MS);

        // Per-config purge + legacy global purge every hour
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (!running) return;
                if (db != null && configStore != null) {
                    for (ConfigStore.Config c : configStore.getAll()) {
                        try { db.purgeForConfig(c.name, c.maxCount, c.maxDays); }
                        catch (Exception e) { android.util.Log.e("LogPortal", "purge failed: " + c.name, e); }
                    }
                    db.purgeOld();
                }
                handler.postDelayed(this, PURGE_INTERVAL_MS);
            }
        });

        // Heartbeat — write current time to SharedPreferences every 5 min so MainActivity
        // (and external pings) can spot a silent kill (last heartbeat older than expected).
        writeHeartbeat();
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (!running) return;
                writeHeartbeat();
                handler.postDelayed(this, HEARTBEAT_INTERVAL_MS);
            }
        });

        return START_STICKY;
    }

    private void writeHeartbeat() {
        SharedPreferences prefs = getSharedPreferences(HEARTBEAT_PREFS, Context.MODE_PRIVATE);
        prefs.edit().putLong(HEARTBEAT_KEY, System.currentTimeMillis()).apply();
    }

    @Override
    public void onDestroy() {
        running = false;
        if (reader != null) reader.stop();
        if (server != null) server.stop();
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createNotificationChannel() {
        NotificationChannel channel = new NotificationChannel(
            CHANNEL_ID, "LogPortal Service",
            NotificationManager.IMPORTANCE_LOW
        );
        channel.setDescription("Keeps LogPortal running in the background");
        channel.setShowBadge(false);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    private Notification buildNotification(long lineCount) {
        Intent intent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String configInfo = "";
        if (configStore != null) {
            int enabled = configStore.getEnabled().size();
            int total = configStore.getAll().size();
            if (total > 0) configInfo = " — " + enabled + "/" + total + " configs active";
        }

        return new NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("LogPortal active")
            .setContentText(lineCount + " logs stored" + configInfo)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .build();
    }

    private void updateNotification() {
        long count = db != null ? db.getCount() : 0;
        getSystemService(NotificationManager.class)
            .notify(NOTIFICATION_ID, buildNotification(count));
    }
}
