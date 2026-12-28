package com.lilinnan.shortcutx.api;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.net.Uri;

import com.lilinnan.shortcutx.ScreenshotFileProvider;

import java.io.File;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * System clipboard operations exposed as {@code api.clipboard}.
 */
public final class ClipboardApi {

    private final ApiHost mHost;

    public ClipboardApi(ApiHost host) {
        this.mHost = host;
    }

    public void set(final String text) {
        mHost.mainHandler.post(() -> {
            try {
                ClipboardManager cm = (ClipboardManager) mHost.context.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("ShortcutX", text == null ? "" : text));
                }
            } catch (Throwable t) {
                mHost.log("clipboard.set error: " + t.getMessage());
            }
        });
    }

    public String get() {
        final AtomicReference<String> ref = new AtomicReference<>("");
        final CountDownLatch latch = new CountDownLatch(1);
        mHost.mainHandler.post(() -> {
            try {
                ClipboardManager cm = (ClipboardManager) mHost.context.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null && cm.getPrimaryClip().getItemCount() > 0) {
                    CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(mHost.context);
                    if (cs != null) ref.set(cs.toString());
                }
            } catch (Throwable t) {
                mHost.log("clipboard.get error: " + t.getMessage());
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return ref.get();
    }

    public boolean setImage(final String filePath) {
        if (filePath == null || filePath.trim().isEmpty()) return false;
        final File file = new File(filePath);
        if (!file.exists()) return false;
        final Uri uri = ScreenshotFileProvider.getUriForFile(file);
        final AtomicBoolean ok = new AtomicBoolean(false);
        final CountDownLatch latch = new CountDownLatch(1);
        mHost.mainHandler.post(() -> {
            try {
                ClipboardManager cm = (ClipboardManager) mHost.context.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newUri(mHost.context.getContentResolver(), "image", uri));
                    ok.set(true);
                }
            } catch (Throwable t) {
                mHost.log("clipboard.setImage error: " + t.getMessage());
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return ok.get();
    }

    public void setHtml(final String label, final String html, final String plainText) {
        mHost.mainHandler.post(() -> {
            try {
                ClipboardManager cm = (ClipboardManager) mHost.context.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newHtmlText(
                            label == null ? "ShortcutX" : label,
                            plainText == null ? "" : plainText,
                            html == null ? "" : html));
                }
            } catch (Throwable t) {
                mHost.log("clipboard.setHtml error: " + t.getMessage());
            }
        });
    }
}
