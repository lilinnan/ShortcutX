package com.lilinnan.shortcutx.api;

import android.media.MediaScannerConnection;

import com.lilinnan.shortcutx.core.RootShell;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Local file system operations exposed as {@code api.fs}.
 */
public final class FsApi {

    private static final long MAX_READ_BYTES = 16L * 1024L * 1024L;
    private final ApiHost mHost;

    public FsApi(ApiHost host) {
        this.mHost = host;
    }

    public String read(String path) {
        if (path == null || path.isEmpty()) return "";
        try {
            File f = new File(path);
            if (f.isFile() && f.canRead()) {
                if (f.length() > MAX_READ_BYTES) {
                    mHost.log("fs.read refused: file exceeds 16MB limit: " + path);
                    return "";
                }
                try (FileInputStream fis = new FileInputStream(f);
                     ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                    byte[] buf = new byte[16 * 1024];
                    int total = 0;
                    int n;
                    while ((n = fis.read(buf)) != -1) {
                        if (total + n > MAX_READ_BYTES) {
                            bos.write(buf, 0, (int) (MAX_READ_BYTES - total));
                            break;
                        }
                        bos.write(buf, 0, n);
                        total += n;
                    }
                    return new String(bos.toByteArray(), StandardCharsets.UTF_8);
                }
            }
            return mHost.shell("cat " + RootShell.quote(path));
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

    public boolean mkdirs(String path) {
        if (path == null || path.isEmpty()) return false;
        try {
            File f = new File(path);
            return f.isDirectory() || f.mkdirs();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public boolean rename(String fromPath, String toPath) {
        if (fromPath == null || fromPath.isEmpty() || toPath == null || toPath.isEmpty()) return false;
        try {
            File src = new File(fromPath);
            File dst = new File(toPath);
            File parent = dst.getParentFile();
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            return src.renameTo(dst);
        } catch (Throwable ignored) {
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

    /** Returns {@code true} if {@code path} exists and is a directory. */
    public boolean isDir(String path) {
        return path != null && !path.isEmpty() && new File(path).isDirectory();
    }

    /** Returns metadata {@code { exists, isDir, isFile, size, lastModified, name, parent }} for {@code path}. */
    public Object stat(String path) {
        JSONObject o = new JSONObject();
        try {
            File f = (path == null || path.isEmpty()) ? null : new File(path);
            boolean exists = f != null && f.exists();
            o.put("exists", exists);
            o.put("isDir", exists && f.isDirectory());
            o.put("isFile", exists && f.isFile());
            o.put("size", exists ? f.length() : -1L);
            o.put("lastModified", exists ? f.lastModified() : 0L);
            o.put("name", f != null ? f.getName() : "");
            o.put("parent", (f != null && f.getParent() != null) ? f.getParent() : "");
        } catch (Throwable ignored) {
        }
        return mHost.toJs(o);
    }

    /** Lists sorted non-hidden subdirectory names inside {@code path} (case-insensitive). */
    public Object listDirs(String path) {
        JSONArray arr = new JSONArray();
        if (path != null && !path.isEmpty()) {
            File[] children = new File(path).listFiles();
            if (children != null) {
                List<String> dirs = new ArrayList<>();
                for (File c : children) {
                    if (c.isDirectory() && !c.getName().startsWith(".")) {
                        dirs.add(c.getName());
                    }
                }
                Collections.sort(dirs, String.CASE_INSENSITIVE_ORDER);
                for (String d : dirs) arr.put(d);
            }
        }
        return mHost.toJs(arr);
    }

    /** Lists detailed entries {@code [{ name, path, isDir, size, lastModified }]} inside {@code path}. */
    public Object listEntries(String path) {
        JSONArray arr = new JSONArray();
        if (path != null && !path.isEmpty()) {
            File[] children = new File(path).listFiles();
            if (children != null) {
                List<File> sorted = new ArrayList<>();
                Collections.addAll(sorted, children);
                sorted.sort((a, b) -> {
                    if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                    return a.getName().compareToIgnoreCase(b.getName());
                });
                for (File c : sorted) {
                    try {
                        JSONObject o = new JSONObject();
                        o.put("name", c.getName());
                        o.put("path", c.getAbsolutePath());
                        o.put("isDir", c.isDirectory());
                        o.put("size", c.isFile() ? c.length() : 0L);
                        o.put("lastModified", c.lastModified());
                        arr.put(o);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return mHost.toJs(arr);
    }

    /**
     * Picks a non-colliding file path inside {@code dir} for {@code fileName}
     * (appending {@code _2}, {@code _3}... when the target already exists).
     */
    public String uniquePath(String dir, String fileName) {
        if (dir == null || dir.isEmpty()) return fileName == null ? "" : fileName;
        if (fileName == null || fileName.isEmpty()) return dir;
        File parent = new File(dir);
        File target = new File(parent, fileName);
        if (!target.exists()) return target.getAbsolutePath();
        int dot = fileName.lastIndexOf('.');
        String stem = dot > 0 ? fileName.substring(0, dot) : fileName;
        String ext = dot > 0 ? fileName.substring(dot) : "";
        for (int i = 2; i <= 999; i++) {
            File cand = new File(parent, stem + "_" + i + ext);
            if (!cand.exists()) return cand.getAbsolutePath();
        }
        return new File(parent, stem + "_" + System.currentTimeMillis() + ext).getAbsolutePath();
    }

    /** Notifies Android MediaScanner so a newly written media file appears in Gallery immediately. */
    public boolean scanMedia(String path) {
        if (path == null || path.trim().isEmpty()) return false;
        try {
            MediaScannerConnection.scanFile(mHost.context, new String[]{path.trim()}, null, null);
            return true;
        } catch (Throwable t) {
            mHost.log("fs.scanMedia error: " + t.getMessage());
            return false;
        }
    }
}
