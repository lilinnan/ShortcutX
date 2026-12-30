package com.lilinnan.shortcutx.api;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaScannerConnection;
import android.os.PowerManager;
import android.util.Base64;
import android.util.DisplayMetrics;

import com.lilinnan.shortcutx.OverlayDialogActivity;
import com.lilinnan.shortcutx.ScreenshotFileProvider;
import com.lilinnan.shortcutx.core.RootShell;
import com.lilinnan.shortcutx.dialog.DialogManager;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Screen capture, display info, touch/key input automation, and image helpers exposed as {@code api.screen}.
 */
public final class ScreenApi {

    private final ApiHost mHost;

    public ScreenApi(ApiHost host) {
        this.mHost = host;
    }

    // =========================================================================
    // Screen Capture
    // =========================================================================

    public String capture() {
        File dir = new File(mHost.context.getCacheDir(), ScreenshotFileProvider.SUBDIR);
        if (!dir.exists() && !dir.mkdirs()) {
            mHost.log("screen.capture: failed to create dir " + dir.getAbsolutePath());
            return null;
        }
        cleanupOldScreenshots(dir);

        String name = "shot_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date()) + ".png";
        File outFile = new File(dir, name);
        String outPath = outFile.getAbsolutePath();
        File rawFile = new File(dir, name + ".raw");
        String rawPath = rawFile.getAbsolutePath();

        int uid = android.os.Process.myUid();
        String qRaw = RootShell.quote(rawPath);
        String qOut = RootShell.quote(outPath);

        // Fast path: raw screencap (~200ms vs ~1300ms for `screencap -p`) so hidden dialogs restore ~1s sooner!
        boolean rawOk = false;
        List<OverlayDialogActivity> hiddenDialogs = DialogManager.hideExcludedForScreenshot();
        try {
            RootShell.Result r = RootShell.exec(
                    false,
                    "screencap " + qRaw + " && chown " + uid + ":" + uid + " " + qRaw + " && chmod 644 " + qRaw,
                    8000, mHost.processTracker());
            rawOk = r.isOk() && rawFile.exists() && rawFile.length() > 16;
            if (!rawOk) {
                // Fallback to PNG screencap if raw dump failed
                RootShell.exec(
                        false,
                        "screencap -p " + qOut + " && chown " + uid + ":" + uid + " " + qOut + " && chmod 644 " + qOut,
                        12000, mHost.processTracker());
            }
        } finally {
            // Immediately unhide loading/excluded dialogs BEFORE PNG encoding starts!
            DialogManager.restoreExcludedAfterScreenshot(hiddenDialogs);
        }

        if (rawOk) {
            boolean encoded = encodeRawScreencapToPng(rawFile, outFile);
            //noinspection ResultOfMethodCallIgnored
            rawFile.delete();
            if (encoded && outFile.exists() && outFile.length() > 0) {
                return outPath;
            }
            // Unexpected pixel format: retry once via standard screencap -p
            List<OverlayDialogActivity> retryHidden = DialogManager.hideExcludedForScreenshot();
            try {
                RootShell.exec(
                        false,
                        "screencap -p " + qOut + " && chown " + uid + ":" + uid + " " + qOut + " && chmod 644 " + qOut,
                        12000, mHost.processTracker());
            } finally {
                DialogManager.restoreExcludedAfterScreenshot(retryHidden);
            }
        }

        if (outFile.exists() && outFile.length() > 0) {
            return outPath;
        }
        mHost.log("screen.capture: file missing or empty: " + outPath);
        return null;
    }

    /**
     * Converts Android raw {@code screencap} output (16-byte LE header: width, height, format, colorspace;
     * format=1 RGBA_8888) into a standard PNG file while any loading dialog is already visible.
     */
    private boolean encodeRawScreencapToPng(File rawFile, File outPng) {
        try (FileInputStream fis = new FileInputStream(rawFile)) {
            long totalLen = rawFile.length();
            if (totalLen < 16 || totalLen > 64L * 1024L * 1024L) return false;
            byte[] hdr = new byte[16];
            if (fis.read(hdr) != 16) return false;

            java.nio.ByteBuffer hbuf = java.nio.ByteBuffer.wrap(hdr).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            int w = hbuf.getInt();
            int h = hbuf.getInt();
            int format = hbuf.getInt();
            // format == 1 -> PIXEL_FORMAT_RGBA_8888 (matches Android Bitmap.Config.ARGB_8888 memory order)
            if (w <= 0 || h <= 0 || w > 8192 || h > 8192 || format != 1) return false;

            long pixelBytesLong = (long) w * (long) h * 4L;
            int headerBytes;
            if (totalLen == 16L + pixelBytesLong) {
                headerBytes = 16;
            } else if (totalLen == 12L + pixelBytesLong) {
                headerBytes = 12;
            } else {
                return false;
            }

            byte[] pixels = new byte[(int) pixelBytesLong];
            int offset = 0;
            if (headerBytes == 12) {
                System.arraycopy(hdr, 12, pixels, 0, 4);
                offset = 4;
            }
            while (offset < pixels.length) {
                int n = fis.read(pixels, offset, pixels.length - offset);
                if (n < 0) return false;
                offset += n;
            }

            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            try {
                bmp.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(pixels));
                try (FileOutputStream fos = new FileOutputStream(outPng)) {
                    return bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
                }
            } finally {
                bmp.recycle();
            }
        } catch (Throwable t) {
            mHost.log("screen.capture raw decode fallback: " + t.getMessage());
            return false;
        }
    }

    public String captureRegion(int x, int y, int width, int height) {
        String fullPath = capture();
        if (fullPath == null) return null;
        try {
            Bitmap src = BitmapFactory.decodeFile(fullPath);
            if (src == null) return null;
            int rx = Math.max(0, Math.min(x, src.getWidth() - 1));
            int ry = Math.max(0, Math.min(y, src.getHeight() - 1));
            int rw = Math.max(1, Math.min(width, src.getWidth() - rx));
            int rh = Math.max(1, Math.min(height, src.getHeight() - ry));
            Bitmap cropped = Bitmap.createBitmap(src, rx, ry, rw, rh);
            src.recycle();

            File outFile = new File(fullPath.replace(".png", "_crop.png"));
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                cropped.compress(Bitmap.CompressFormat.PNG, 100, fos);
            }
            cropped.recycle();
            mHost.root.fs.delete(fullPath);
            return outFile.getAbsolutePath();
        } catch (Throwable t) {
            mHost.log("screen.captureRegion error: " + t.getMessage());
            return fullPath;
        }
    }

    public String captureToGallery() {
        String name = "ShortcutX_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".png";
        String path = "/sdcard/Pictures/ShortcutX/" + name;
        List<OverlayDialogActivity> hiddenDialogs = DialogManager.hideExcludedForScreenshot();
        try {
            mHost.shell("mkdir -p /sdcard/Pictures/ShortcutX && screencap -p " + RootShell.quote(path));
        } finally {
            DialogManager.restoreExcludedAfterScreenshot(hiddenDialogs);
        }
        try {
            MediaScannerConnection.scanFile(mHost.context, new String[]{path}, new String[]{"image/png"}, null);
        } catch (Throwable ignored) {
        }
        return path;
    }

    private void cleanupOldScreenshots(File dir) {
        File[] files = dir.listFiles();
        if (files == null || files.length <= 10) return;
        long now = System.currentTimeMillis();
        for (File f : files) {
            if (now - f.lastModified() > 10 * 60 * 1000L) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    // =========================================================================
    // Display State & Geometry
    // =========================================================================

    /** Returns {@code { width, height }} as a native JS object. */
    public Object size() {
        JSONObject obj = new JSONObject();
        try {
            DisplayMetrics dm = mHost.context.getResources().getDisplayMetrics();
            obj.put("width", dm.widthPixels);
            obj.put("height", dm.heightPixels);
        } catch (Throwable ignored) {
        }
        return mHost.toJs(obj);
    }

    public String orientation() {
        int o = mHost.context.getResources().getConfiguration().orientation;
        return o == Configuration.ORIENTATION_LANDSCAPE ? "landscape" : "portrait";
    }

    public boolean isOn() {
        try {
            PowerManager pm = (PowerManager) mHost.context.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isInteractive();
        } catch (Throwable ignored) {
            return true;
        }
    }

    public boolean isLocked() {
        try {
            KeyguardManager km = (KeyguardManager) mHost.context.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public void wake() {
        key(224);
    }

    public void lock() {
        key(223);
    }

    // =========================================================================
    // Input & Navigation Automation
    // =========================================================================

    public void tap(int x, int y) {
        mHost.shell("input tap " + x + " " + y);
    }

    public void swipe(int x1, int y1, int x2, int y2, int durationMs) {
        mHost.shell("input swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " " + Math.max(50, durationMs));
    }

    public void key(int keyCode) {
        mHost.shell("input keyevent " + keyCode);
    }

    public void inputText(String text) {
        if (text == null || text.isEmpty()) return;
        String safe = text.replace(" ", "%s").replace("'", "'\\''");
        mHost.shell("input text '" + safe + "'");
    }

    public void home() {
        key(3);
    }

    public void back() {
        key(4);
    }

    public void recents() {
        key(187);
    }

    public void splitScreen() {
        mHost.shell("service call statusbar 1 || input keyevent 187");
    }

    public void expandNotifications() {
        mHost.shell("cmd statusbar expand-notifications");
    }

    public void expandQuickSettings() {
        mHost.shell("cmd statusbar expand-settings");
    }

    // =========================================================================
    // Image Processing
    // =========================================================================

    /** Returns {@code { width, height }} of an image file as a native JS object. */
    public Object imageSize(String filePath) {
        JSONObject obj = new JSONObject();
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(filePath, opts);
            obj.put("width", opts.outWidth);
            obj.put("height", opts.outHeight);
        } catch (Throwable t) {
            mHost.log("screen.imageSize error: " + t.getMessage());
            try {
                obj.put("width", 0);
                obj.put("height", 0);
            } catch (Exception ignored) {
            }
        }
        return mHost.toJs(obj);
    }

    public String resizeImage(String filePath, int maxWidth) {
        try {
            Bitmap src = BitmapFactory.decodeFile(filePath);
            if (src == null) return filePath;
            int w = src.getWidth();
            int h = src.getHeight();
            if (w <= maxWidth || maxWidth <= 0) {
                src.recycle();
                return filePath;
            }
            int newH = Math.max(1, (int) ((long) h * maxWidth / w));
            Bitmap scaled = Bitmap.createScaledBitmap(src, maxWidth, newH, true);
            src.recycle();
            String outPath = deriveSiblingPng(filePath, "_resized");
            try (FileOutputStream fos = new FileOutputStream(outPath)) {
                scaled.compress(Bitmap.CompressFormat.PNG, 90, fos);
            }
            scaled.recycle();
            return outPath;
        } catch (Throwable t) {
            mHost.log("screen.resizeImage error: " + t.getMessage());
            return filePath;
        }
    }

    public String cropCenter(String filePath, double widthRatio, double heightRatio) {
        try {
            Bitmap src = BitmapFactory.decodeFile(filePath);
            if (src == null) return filePath;
            double wr = Math.max(0.05, Math.min(1.0, widthRatio));
            double hr = Math.max(0.05, Math.min(1.0, heightRatio));
            int cw = Math.max(1, (int) (src.getWidth() * wr));
            int ch = Math.max(1, (int) (src.getHeight() * hr));
            int x = Math.max(0, (src.getWidth() - cw) / 2);
            int y = Math.max(0, (src.getHeight() - ch) / 2);
            Bitmap cropped = Bitmap.createBitmap(src, x, y, cw, ch);
            src.recycle();
            String outPath = deriveSiblingPng(filePath, "_center");
            try (FileOutputStream fos = new FileOutputStream(outPath)) {
                cropped.compress(Bitmap.CompressFormat.PNG, 95, fos);
            }
            cropped.recycle();
            return outPath;
        } catch (Throwable t) {
            mHost.log("screen.cropCenter error: " + t.getMessage());
            return filePath;
        }
    }

    private static String deriveSiblingPng(String filePath, String suffix) {
        File f = new File(filePath);
        String name = f.getName();
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        return new File(f.getParentFile(), stem + suffix + ".png").getAbsolutePath();
    }

    public String imageToBase64(String filePath) {
        try (FileInputStream fis = new FileInputStream(filePath);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable t) {
            mHost.log("screen.imageToBase64 error: " + t.getMessage());
            return "";
        }
    }
}
