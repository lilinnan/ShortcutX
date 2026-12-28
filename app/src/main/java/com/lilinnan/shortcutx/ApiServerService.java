package com.lilinnan.shortcutx;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * Keeps the localhost HTTP API ({@link ApiServer}) alive while the ShortcutX App would
 * otherwise be frozen / killed in the background, so a PC-side AI can keep calling it
 * (through {@code adb forward tcp:18765 tcp:18765}).
 */
public class ApiServerService extends Service {

    private static final String CHANNEL_ID = "shortcutx_api_server";
    private static final int NOTIF_ID = 9002;

    public static void start(Context context) {
        try {
            Intent i = new Intent(context, ApiServerService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i);
            } else {
                context.startService(i);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void stop(Context context) {
        try {
            context.stopService(new Intent(context, ApiServerService.class));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        promoteToForeground("ShortcutX API 服务运行中 · 127.0.0.1:" + ApiServer.PORT);
        ApiServer.start(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        promoteToForeground("ShortcutX API 服务运行中 · 127.0.0.1:" + ApiServer.PORT);
        if (!ApiServer.isRunning()) {
            ApiServer.start(this);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        ApiServer.stop();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void promoteToForeground(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "ShortcutX API 服务", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                ch.enableVibration(false);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CHANNEL_ID)
                    : new Notification.Builder(this);
            b.setSmallIcon(android.R.drawable.stat_sys_upload)
                    .setContentTitle("ShortcutX API")
                    .setContentText(text)
                    .setOngoing(true);
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, b.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_ID, b.build());
            }
        } catch (Throwable ignored) {
        }
    }
}
