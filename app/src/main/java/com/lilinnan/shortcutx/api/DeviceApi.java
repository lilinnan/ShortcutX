package com.lilinnan.shortcutx.api;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.display.DisplayManager;
import android.os.BatteryManager;
import android.os.Environment;
import android.os.StatFs;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.provider.Settings;
import android.view.Display;

import com.lilinnan.shortcutx.core.RootShell;
import com.lilinnan.shortcutx.dialog.RhinoBridge;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Hardware sensors, system toggles, notifications, alarms/timers, and SettingsProvider APIs
 * exposed as {@code api.device}.
 */
public final class DeviceApi {

    private static final String NOTIF_CHANNEL_ID = "shortcutx_script_notif";
    private static final AtomicBoolean sTorchState = new AtomicBoolean(false);
    private static final AtomicInteger sNotifSeq = new AtomicInteger(100);

    private final ApiHost mHost;

    public DeviceApi(ApiHost host) {
        this.mHost = host;
    }

    // =========================================================================
    // Battery, Memory, Storage & Sensors
    // =========================================================================

    /** Returns {@code { level, charging, temperature }} as a native JS object. */
    public Object battery() {
        JSONObject obj = new JSONObject();
        int levelPct = -1;
        boolean charging = false;
        double temp = 0.0;
        try {
            Intent i = mHost.context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i != null) {
                int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                levelPct = scale > 0 ? (level * 100 / scale) : level;
                int status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                        || status == BatteryManager.BATTERY_STATUS_FULL;
                temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0;
            }
        } catch (Throwable t) {
            mHost.log("device.battery error: " + t.getMessage());
        }
        try {
            obj.put("level", levelPct);
            obj.put("charging", charging);
            obj.put("temperature", temp);
        } catch (Exception ignored) {
        }
        return mHost.toJs(obj);
    }

    public boolean isCharging() {
        try {
            Intent i = mHost.context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i != null) {
                int status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                return status == BatteryManager.BATTERY_STATUS_CHARGING
                        || status == BatteryManager.BATTERY_STATUS_FULL;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** Returns {@code { availMB, totalMB, lowMemory }} as a native JS object. */
    public Object memory() {
        JSONObject obj = new JSONObject();
        long availMB = 0;
        long totalMB = 0;
        boolean lowMem = false;
        try {
            ActivityManager am = (ActivityManager) mHost.context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                availMB = mi.availMem / (1024L * 1024L);
                totalMB = mi.totalMem / (1024L * 1024L);
                lowMem = mi.lowMemory;
            }
        } catch (Throwable ignored) {
        }
        try {
            obj.put("availMB", availMB);
            obj.put("totalMB", totalMB);
            obj.put("lowMemory", lowMem);
        } catch (Exception ignored) {
        }
        return mHost.toJs(obj);
    }

    public long freeStorageMB() {
        try {
            StatFs sf = new StatFs(Environment.getDataDirectory().getPath());
            return sf.getAvailableBytes() / (1024L * 1024L);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    public float lightSensor() {
        final AtomicReference<Float> lux = new AtomicReference<>(-1f);
        final CountDownLatch latch = new CountDownLatch(1);
        try {
            SensorManager sm = (SensorManager) mHost.context.getSystemService(Context.SENSOR_SERVICE);
            Sensor sensor = sm != null ? sm.getDefaultSensor(Sensor.TYPE_LIGHT) : null;
            if (sm == null || sensor == null) return -1f;
            SensorEventListener listener = new SensorEventListener() {
                @Override
                public void onSensorChanged(SensorEvent event) {
                    if (event.values != null && event.values.length > 0) lux.set(event.values[0]);
                    sm.unregisterListener(this);
                    latch.countDown();
                }
                @Override public void onAccuracyChanged(Sensor s, int a) {}
            };
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_FASTEST);
            latch.await(1, TimeUnit.SECONDS);
            sm.unregisterListener(listener);
        } catch (Throwable ignored) {
        }
        return lux.get();
    }

    // =========================================================================
    // Flashlight, Display & System Toggles
    // =========================================================================

    public boolean torch(boolean on) {
        try {
            CameraManager cm = (CameraManager) mHost.context.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return false;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Boolean hasFlash = cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                if (Boolean.TRUE.equals(hasFlash) && facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    cm.setTorchMode(id, on);
                    sTorchState.set(on);
                    return true;
                }
            }
        } catch (Throwable t) {
            mHost.log("device.torch error: " + t.getMessage());
        }
        return false;
    }

    public boolean toggleTorch() {
        return torch(!sTorchState.get());
    }

    public int brightness() {
        String v = getSetting("system", "screen_brightness");
        try {
            return v == null ? -1 : Integer.parseInt(v);
        } catch (Exception e) {
            return -1;
        }
    }

    public void setBrightness(int level) {
        int clamped = Math.max(1, Math.min(255, level));
        putSetting("system", "screen_brightness_mode", "0");
        putSetting("system", "screen_brightness", String.valueOf(clamped));
    }

    public float refreshRate() {
        try {
            DisplayManager dm = (DisplayManager) mHost.context.getSystemService(Context.DISPLAY_SERVICE);
            Display d = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
            return d != null ? d.getRefreshRate() : 60f;
        } catch (Throwable ignored) {
            return 60f;
        }
    }

    public void setRefreshRate(int hz) {
        putSetting("system", "peak_refresh_rate", String.valueOf(hz));
        putSetting("system", "min_refresh_rate", String.valueOf(hz));
        putSetting("system", "user_refresh_rate", String.valueOf(hz));
    }

    public int screenTimeout() {
        String v = getSetting("system", "screen_off_timeout");
        try {
            return v == null ? -1 : Integer.parseInt(v);
        } catch (Exception e) {
            return -1;
        }
    }

    public void setScreenTimeout(int ms) {
        putSetting("system", "screen_off_timeout", String.valueOf(Math.max(15000, ms)));
    }

    public void setRotationLock(boolean locked) {
        putSetting("system", "accelerometer_rotation", locked ? "0" : "1");
    }

    public void setDarkMode(boolean on) {
        mHost.shell("cmd uimode night " + (on ? "yes" : "no"));
    }

    public void setWifi(boolean on) {
        mHost.shell("svc wifi " + (on ? "enable" : "disable"));
    }

    public boolean isWifiOn() {
        return "1".equals(getSetting("global", "wifi_on"));
    }

    public void setData(boolean on) {
        mHost.shell("svc data " + (on ? "enable" : "disable"));
    }

    public void setBluetooth(boolean on) {
        mHost.shell("cmd bluetooth_manager " + (on ? "enable" : "disable"));
    }

    public boolean isBluetoothOn() {
        return "1".equals(getSetting("global", "bluetooth_on"));
    }

    public String bluetoothDevices() {
        return mHost.shell("dumpsys bluetooth_manager | grep -E 'Connected devices|mCurrentDevice' | head -n 10");
    }

    public void setAirplaneMode(boolean on) {
        mHost.shell("cmd connectivity airplane-mode " + (on ? "enable" : "disable"));
    }

    public boolean isAirplaneMode() {
        return "1".equals(getSetting("global", "airplane_mode_on"));
    }

    public void setDnd(boolean on) {
        mHost.shell("cmd notification set_dnd " + (on ? "on" : "off"));
    }

    // =========================================================================
    // Haptics, Notifications, Alarms & Timers
    // =========================================================================

    private Vibrator getVibrator() {
        VibratorManager vm = (VibratorManager) mHost.context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
        return vm != null ? vm.getDefaultVibrator() : null;
    }

    public void vibrate(long ms) {
        try {
            Vibrator vibrator = getVibrator();
            if (vibrator != null && vibrator.hasVibrator()) {
                vibrator.vibrate(VibrationEffect.createOneShot(Math.max(10, ms), VibrationEffect.DEFAULT_AMPLITUDE));
            }
        } catch (Throwable t) {
            mHost.log("device.vibrate error: " + t.getMessage());
        }
    }

    public void vibratePattern(Object rawPattern) {
        try {
            Vibrator vibrator = getVibrator();
            if (vibrator == null || !vibrator.hasVibrator()) return;
            JSONArray arr = RhinoBridge.toJsonArray(rawPattern);
            if (arr.length() == 0) return;
            long[] pattern = new long[arr.length()];
            for (int i = 0; i < arr.length(); i++) {
                pattern[i] = Math.max(0L, arr.optLong(i, 0L));
            }
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1));
        } catch (Throwable t) {
            mHost.log("device.vibratePattern error: " + t.getMessage());
        }
    }

    public void notify(String title, String text) {
        try {
            NotificationManager nm = (NotificationManager) mHost.context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(
                    NOTIF_CHANNEL_ID, "ShortcutX 脚本通知", NotificationManager.IMPORTANCE_DEFAULT);
            nm.createNotificationChannel(ch);
            Notification.Builder b = new Notification.Builder(mHost.context, NOTIF_CHANNEL_ID);
            b.setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle(title == null ? "ShortcutX" : title)
                    .setContentText(text == null ? "" : text)
                    .setAutoCancel(true);
            nm.notify(sNotifSeq.incrementAndGet(), b.build());
        } catch (Throwable t) {
            mHost.log("device.notify error: " + t.getMessage());
        }
    }

    public String notifications() {
        return mHost.shell("dumpsys notification --noredact | grep -E 'pkg=|android.title=|android.text=' | head -n 60");
    }

    public void cancelNotifications() {
        try {
            NotificationManager nm = (NotificationManager) mHost.context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancelAll();
        } catch (Throwable ignored) {
        }
    }

    public void setAlarm(int hour, int minute, String label) {
        String safe = (label == null ? "ShortcutX 闹钟" : label).replace("'", "'\\''");
        mHost.shell("am start -a android.intent.action.SET_ALARM"
                + " --ei android.intent.extra.alarm.HOUR " + hour
                + " --ei android.intent.extra.alarm.MINUTES " + minute
                + " --es android.intent.extra.alarm.MESSAGE '" + safe + "'"
                + " --ez android.intent.extra.alarm.SKIP_UI true"
                + " -f 0x10000000");
    }

    public void startTimer(int seconds, String label) {
        String safe = (label == null ? "ShortcutX 倒计时" : label).replace("'", "'\\''");
        mHost.shell("am start -a android.intent.action.SET_TIMER"
                + " --ei android.intent.extra.alarm.LENGTH " + Math.max(1, seconds)
                + " --es android.intent.extra.alarm.MESSAGE '" + safe + "'"
                + " --ez android.intent.extra.alarm.SKIP_UI true"
                + " -f 0x10000000");
    }

    // =========================================================================
    // SettingsProvider & Power Controls
    // =========================================================================

    public String getSetting(String namespace, String key) {
        try {
            switch (namespace == null ? "system" : namespace.toLowerCase(Locale.ROOT)) {
                case "secure":
                    return Settings.Secure.getString(mHost.context.getContentResolver(), key);
                case "global":
                    return Settings.Global.getString(mHost.context.getContentResolver(), key);
                default:
                    return Settings.System.getString(mHost.context.getContentResolver(), key);
            }
        } catch (Throwable t) {
            mHost.log("device.getSetting error: " + t.getMessage());
            return null;
        }
    }

    public boolean putSetting(String namespace, String key, String value) {
        if (key == null || !key.matches("^[a-zA-Z0-9._-]+$")) {
            mHost.log("device.putSetting invalid key: " + key);
            return false;
        }
        String rawNs = namespace == null ? "system" : namespace.toLowerCase(Locale.ROOT);
        String ns = ("secure".equals(rawNs) || "global".equals(rawNs)) ? rawNs : "system";
        try {
            if ("secure".equals(ns)) {
                Settings.Secure.putString(mHost.context.getContentResolver(), key, value);
            } else if ("global".equals(ns)) {
                Settings.Global.putString(mHost.context.getContentResolver(), key, value);
            } else {
                Settings.System.putString(mHost.context.getContentResolver(), key, value);
            }
            return true;
        } catch (Throwable ignored) {
            String cmd = value == null
                    ? "settings delete " + ns + " " + RootShell.quote(key)
                    : "settings put " + ns + " " + RootShell.quote(key) + " " + RootShell.quote(value);
            return RootShell.exec(false, cmd, 5000L, mHost.processTracker()).isOk();
        }
    }

    public void reboot() {
        mHost.shell("reboot");
    }

    public void softReboot() {
        mHost.shell("killall system_server");
    }
}
