package com.lilinnan.shortcutx;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;

/**
 * Foreground service keeping the localhost MCP server ({@link McpServer}) alive while ShortcutX
 * is in the background, so AI agents on PC can communicate over {@code adb forward}.
 */
public class McpServerService extends Service {

    private static final String CHANNEL_ID = "shortcutx_mcp_server";
    private static final int NOTIF_ID = 9002;

    public static void start(Context context) {
        try {
            context.getApplicationContext().startForegroundService(
                    new Intent(context.getApplicationContext(), McpServerService.class));
        } catch (Throwable ignored) {
        }
    }

    public static void stop(Context context) {
        try {
            context.getApplicationContext().stopService(
                    new Intent(context.getApplicationContext(), McpServerService.class));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        promoteToForeground("MCP 服务运行中 · 127.0.0.1:" + McpServer.PORT + McpServer.ENDPOINT_PATH);
        McpServer.start(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        promoteToForeground("MCP 服务运行中 · 127.0.0.1:" + McpServer.PORT + McpServer.ENDPOINT_PATH);
        if (!McpServer.isRunning()) {
            McpServer.start(this);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        McpServer.stop();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void promoteToForeground(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "ShortcutX MCP 服务", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                ch.enableVibration(false);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
            }
            Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_upload)
                    .setContentTitle("ShortcutX MCP")
                    .setContentText(text)
                    .setOngoing(true);
            startForeground(NOTIF_ID, b.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } catch (Throwable ignored) {
        }
    }
}
