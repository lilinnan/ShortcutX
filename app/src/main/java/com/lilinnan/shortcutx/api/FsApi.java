package com.lilinnan.shortcutx.api;

import org.json.JSONArray;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * File system operations exposed as {@code api.fs}.
 */
public final class FsApi {

    private final ApiHost mHost;

    public FsApi(ApiHost host) {
        this.mHost = host;
    }

    public String read(String path) {
        if (path == null || path.isEmpty()) return "";
        try {
            File f = new File(path);
            if (f.canRead()) {
                byte[] data = new byte[(int) f.length()];
                try (FileInputStream fis = new FileInputStream(f)) {
                    int read = fis.read(data);
                    return read > 0 ? new String(data, 0, read, StandardCharsets.UTF_8) : "";
                }
            }
            return mHost.shell("cat '" + path.replace("'", "'\\''") + "'");
        } catch (Throwable t) {
            mHost.log("fs.read error: " + t.getMessage());
            return "";
        }
    }

    public boolean write(String path, String content) {
        if (path == null || path.isEmpty()) return false;
        try {
            File f = new File(path);
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write((content == null ? "" : content).getBytes(StandardCharsets.UTF_8));
            }
            return true;
        } catch (Throwable t) {
            mHost.log("fs.write error: " + t.getMessage());
            return false;
        }
    }

    public boolean delete(String path) {
        if (path == null || path.isEmpty()) return false;
        try {
            File f = new File(path);
            if (f.exists()) return f.delete();
        } catch (Throwable ignored) {
        }
        return false;
    }

    public boolean exists(String path) {
        return path != null && !path.isEmpty() && new File(path).exists();
    }

    public long size(String path) {
        if (path == null || path.isEmpty()) return -1;
        File f = new File(path);
        return f.exists() ? f.length() : -1;
    }

    /** Lists directory entry names as a native JS string array. */
    public Object list(String path) {
        JSONArray arr = new JSONArray();
        if (path != null && !path.isEmpty()) {
            String[] names = new File(path).list();
            if (names != null) {
                for (String n : names) arr.put(n);
            }
        }
        return mHost.toJs(arr);
    }
}
