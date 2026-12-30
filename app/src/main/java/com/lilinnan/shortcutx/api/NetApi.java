package com.lilinnan.shortcutx.api;

import android.app.DownloadManager;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Environment;

import com.lilinnan.shortcutx.core.RootShell;
import com.lilinnan.shortcutx.dialog.RhinoBridge;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.javascript.Function;
import org.mozilla.javascript.Scriptable;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HTTP requests, file downloads (built-in streaming + Android DownloadManager), multipart uploads,
 * and network diagnostics exposed as {@code api.net}.
 *
 * <p>All structured methods return native JS objects and honor cooperative script cancellation
 * ({@code api.isStopped()} / notification Stop button).</p>
 */
public final class NetApi {

    private static final int MAX_REDIRECTS = 8;
    private static final int MAX_TEXT_BODY_BYTES = 16 * 1024 * 1024;
    private static final long PROGRESS_THROTTLE_MS = 120L;
    private static final Pattern CONTENT_DISPOSITION_FILENAME =
            Pattern.compile("filename\\*?=(?:UTF-8''|\"?)([^\";\\r\\n]+)\"?", Pattern.CASE_INSENSITIVE);
    private static final Pattern CONTENT_RANGE_TOTAL =
            Pattern.compile("bytes\\s+\\d+-\\d+/(\\d+)", Pattern.CASE_INSENSITIVE);

    private final ApiHost mHost;

    public NetApi(ApiHost host) {
        this.mHost = host;
    }

    // =========================================================================
    // Basic HTTP (GET / POST) & Full Structured Request
    // =========================================================================

    public String get(String urlStr) {
        return get(urlStr, null);
    }

    public String get(String urlStr, Object headers) {
        JSONObject res = requestInternal("GET", urlStr, null, headers, 10_000, 20_000, true);
        return res.optString("body", "");
    }

    public String post(String urlStr, Object body) {
        return post(urlStr, body, null);
    }

    public String post(String urlStr, Object body, Object headers) {
        JSONObject res = requestInternal("POST", urlStr, normalizeBody(body), headers, 10_000, 20_000, true);
        return res.optString("body", "");
    }

    /**
     * Full-featured HTTP request returning a native JS object:
     * {@code { ok, status, finalUrl, headers, setCookies, body, error }}.
     *
     * <p>Accepts {@code opts = { url, method?, headers?, body?, timeoutMs?, connectTimeoutMs?,
     * readTimeoutMs?, followRedirects? }}.</p>
     */
    public Object request(Object optsRaw) {
        JSONObject opts = RhinoBridge.toJsonObject(optsRaw);
        if (opts == null || opts.optString("url", "").trim().isEmpty()) {
            return mHost.toJs(errorResponse("缺少 url 参数"));
        }
        String url = opts.optString("url", "").trim();
        String method = opts.optString("method", "GET").trim().toUpperCase(Locale.ROOT);
        if (method.isEmpty()) method = "GET";
        Object bodyObj = opts.has("body") && !opts.isNull("body") ? opts.opt("body") : null;
        String bodyStr = bodyObj == null ? null : normalizeBody(bodyObj);
        JSONObject headers = opts.optJSONObject("headers");
        int timeoutMs = opts.optInt("timeoutMs", 0);
        int connectMs = opts.optInt("connectTimeoutMs", timeoutMs > 0 ? Math.min(timeoutMs, 15_000) : 15_000);
        int readMs = opts.optInt("readTimeoutMs", timeoutMs > 0 ? timeoutMs : 30_000);
        boolean followRedirects = opts.optBoolean("followRedirects", true);

        JSONObject res = requestInternal(method, url, bodyStr, headers, connectMs, readMs, followRedirects);
        return mHost.toJs(res);
    }

    /**
     * Probes a remote URL (HEAD with redirect following, falling back to {@code Range: bytes=0-0}
     * GET if the server rejects HEAD) and returns
     * {@code { ok, status, contentLength, contentType, fileName, finalUrl, headers, error }}.
     */
    public Object head(String urlStr) {
        return head(urlStr, null);
    }

    public Object head(String urlStr, Object headers) {
        return probeInternal(urlStr, headers, 10_000, 15_000);
    }

    public Object probe(String urlStr, Object optsRaw) {
        JSONObject opts = RhinoBridge.toJsonObject(optsRaw);
        JSONObject headers = opts != null ? opts.optJSONObject("headers") : null;
        int connectMs = opts != null ? opts.optInt("connectTimeoutMs", 10_000) : 10_000;
        int readMs = opts != null ? opts.optInt("readTimeoutMs", 15_000) : 15_000;
        return probeInternal(urlStr, headers, connectMs, readMs);
    }

    /**
     * Probes multiple remote URLs in parallel (HEAD with automatic {@code Range: bytes=0-0} fallback).
     *
     * <p>{@code items} is a JS array of URL strings or {@code { url, headers? }} objects.
     * Optional {@code opts}: {@code { headers?, concurrency?(default 4, max 8), connectTimeoutMs?,
     * readTimeoutMs?, onProgress?: function({ done, total, index, result }) }} (return {@code false}
     * from {@code onProgress} to cancel remaining probes). {@code onProgress} is always invoked on the
     * calling Rhino thread.</p>
     */
    public Object probeAll(Object itemsRaw) {
        return probeAll(itemsRaw, null);
    }

    public Object probeAll(Object itemsRaw, Object optsRaw) {
        JSONArray items = RhinoBridge.toJsonArray(itemsRaw);
        int total = items.length();
        JSONArray out = new JSONArray();
        if (total == 0) return mHost.toJs(out);

        Function onProgress = extractJsFunction(optsRaw, "onProgress");
        JSONObject opts = RhinoBridge.toJsonObject(optsRaw);
        JSONObject sharedHeaders = opts != null ? opts.optJSONObject("headers") : null;
        int concurrency = opts != null ? opts.optInt("concurrency", 4) : 4;
        concurrency = Math.max(1, Math.min(8, Math.min(concurrency, total)));
        int connectMs = opts != null ? opts.optInt("connectTimeoutMs", 8_000) : 8_000;
        int readMs = opts != null ? opts.optInt("readTimeoutMs", 12_000) : 12_000;

        JSONObject[] results = new JSONObject[total];
        for (int i = 0; i < total; i++) {
            results[i] = errorResponse("已取消");
        }

        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CompletionService<IndexedProbe> ecs = new ExecutorCompletionService<>(pool);
        List<Future<IndexedProbe>> futures = new ArrayList<>(total);
        try {
            for (int i = 0; i < total; i++) {
                final int idx = i;
                Object el = items.opt(i);
                final String url;
                final JSONObject mergedHeaders = cloneHeaders(sharedHeaders);
                if (el instanceof JSONObject) {
                    JSONObject itemObj = (JSONObject) el;
                    url = itemObj.optString("url", "").trim();
                    JSONObject itemHeaders = itemObj.optJSONObject("headers");
                    if (itemHeaders != null) {
                        Iterator<String> it = itemHeaders.keys();
                        while (it.hasNext()) {
                            String k = it.next();
                            mergedHeaders.put(k, itemHeaders.optString(k, ""));
                        }
                    }
                } else {
                    url = el == null ? "" : String.valueOf(el).trim();
                }
                final int cMs = connectMs;
                final int rMs = readMs;
                futures.add(ecs.submit((Callable<IndexedProbe>) () -> {
                    if (mHost.isStopped() || Thread.currentThread().isInterrupted()) {
                        return new IndexedProbe(idx, errorResponse("已取消"));
                    }
                    return new IndexedProbe(idx, probeJson(url, mergedHeaders, cMs, rMs));
                }));
            }

            boolean canceled = false;
            int done = 0;
            while (done < total) {
                if (mHost.isStopped()) {
                    canceled = true;
                    break;
                }
                Future<IndexedProbe> f = ecs.take();
                done++;
                IndexedProbe ip;
                try {
                    ip = f.get();
                } catch (Throwable t) {
                    continue;
                }
                if (ip != null && ip.index >= 0 && ip.index < total) {
                    results[ip.index] = ip.result;
                    if (onProgress != null) {
                        boolean keepGoing = invokeProbeProgressCallback(onProgress, done, total, ip.index, ip.result);
                        if (!keepGoing || mHost.isStopped()) {
                            canceled = true;
                            break;
                        }
                    }
                }
            }
            if (canceled) {
                for (Future<IndexedProbe> f : futures) {
                    f.cancel(true);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            for (Future<IndexedProbe> f : futures) {
                f.cancel(true);
            }
        } catch (Throwable t) {
            mHost.log("net.probeAll error: " + t.getMessage());
        } finally {
            pool.shutdownNow();
        }

        for (int i = 0; i < total; i++) {
            out.put(results[i]);
        }
        return mHost.toJs(out);
    }

    private static final class IndexedProbe {
        final int index;
        final JSONObject result;

        IndexedProbe(int index, JSONObject result) {
            this.index = index;
            this.result = result;
        }
    }

    private Object probeInternal(String urlStr, Object headersRaw, int connectMs, int readMs) {
        return mHost.toJs(probeJson(urlStr, RhinoBridge.toJsonObject(headersRaw), connectMs, readMs));
    }

    private JSONObject probeJson(String urlStr, JSONObject headers, int connectMs, int readMs) {
        JSONObject out = new JSONObject();
        if (urlStr == null || urlStr.trim().isEmpty()) {
            return errorResponse("url 不能为空");
        }
        HttpURLConnection conn = null;
        try {
            RedirectResult rr = openWithRedirects("HEAD", urlStr.trim(), headers, connectMs, readMs, true);
            conn = rr.conn;
            int code = conn.getResponseCode();
            long contentLength = conn.getContentLengthLong();
            String contentType = conn.getContentType();
            String contentDisp = conn.getHeaderField("Content-Disposition");
            String finalUrl = rr.finalUrl;
            JSONObject respHeaders = extractHeaders(conn);

            // Some CDNs (Douyin/Kuaishou/Bilibili) reject HEAD (405/403) or omit Content-Length:
            // fallback to a 1-byte Range GET to obtain Content-Range total size cleanly.
            if (code == 405 || code == 403 || code == 400 || (code >= 200 && code < 300 && contentLength <= 0)) {
                conn.disconnect();
                mHost.untrackConnection(conn);
                conn = null;
                JSONObject rangeHeaders = cloneHeaders(headers);
                rangeHeaders.put("Range", "bytes=0-0");
                RedirectResult rr2 = openWithRedirects("GET", urlStr.trim(), rangeHeaders, connectMs, readMs, true);
                conn = rr2.conn;
                int code2 = conn.getResponseCode();
                if (code2 >= 200 && code2 < 300) {
                    code = code2;
                    finalUrl = rr2.finalUrl;
                    respHeaders = extractHeaders(conn);
                    contentType = conn.getContentType();
                    contentDisp = conn.getHeaderField("Content-Disposition");
                    String cr = conn.getHeaderField("Content-Range");
                    long parsed = parseContentRangeTotal(cr);
                    if (parsed > 0) {
                        contentLength = parsed;
                    } else if (conn.getContentLengthLong() > 0 && code2 == 200) {
                        contentLength = conn.getContentLengthLong();
                    }
                }
            }

            out.put("ok", code >= 200 && code < 300);
            out.put("status", code);
            out.put("contentLength", Math.max(0L, contentLength));
            out.put("contentType", contentType == null ? "" : contentType);
            out.put("fileName", resolveFileName(contentDisp, finalUrl, contentType));
            out.put("finalUrl", finalUrl);
            out.put("headers", respHeaders);
            out.put("error", code >= 200 && code < 300 ? "" : ("HTTP " + code));
            return out;
        } catch (Throwable t) {
            return errorResponse(t.getMessage());
        } finally {
            if (conn != null) {
                mHost.untrackConnection(conn);
                conn.disconnect();
            }
        }
    }

    // =========================================================================
    // Streaming File Download (with Progress, Resume, Cancel & Media Scan)
    // =========================================================================

    public Object download(String urlStr, String destPath) {
        return download(urlStr, destPath, null);
    }

    /**
     * Streams a remote file to {@code destPath} (or into {@code destPath} if it is a directory).
     *
     * <p>{@code opts} supports:</p>
     * <ul>
     *   <li>{@code headers}: JS object of request headers (e.g. {@code User-Agent}, {@code Referer}, {@code Cookie})</li>
     *   <li>{@code method}: HTTP method (default {@code "GET"})</li>
     *   <li>{@code body}: optional request body for POST downloads</li>
     *   <li>{@code connectTimeoutMs} (default 15000), {@code readTimeoutMs} (default 60000)</li>
     *   <li>{@code followRedirects}: default {@code true}</li>
     *   <li>{@code overwrite}: default {@code true}; if {@code false} and {@code uniqueName: true}, appends {@code (1)}</li>
     *   <li>{@code uniqueName}: default {@code false}; picks a non-colliding filename in the destination directory</li>
     *   <li>{@code resume}: default {@code false}; preserves and resumes partial {@code .part} files via HTTP Range</li>
     *   <li>{@code scanMedia}: default {@code true} for {@code /sdcard} / {@code /storage/emulated} paths</li>
     *   <li>{@code onProgress}: {@code function({ downloaded, total, percent, speedBps })} — return {@code false} to cancel</li>
     * </ul>
     *
     * @return native JS object {@code { ok, status, path, fileName, size, total, contentType, canceled, error }}
     */
    public Object download(String urlStr, String destPath, Object optsRaw) {
        JSONObject out = new JSONObject();
        if (urlStr == null || urlStr.trim().isEmpty()) {
            return mHost.toJs(downloadError("url 不能为空", false));
        }
        if (destPath == null || destPath.trim().isEmpty()) {
            return mHost.toJs(downloadError("destPath 不能为空", false));
        }

        Function onProgress = extractJsFunction(optsRaw, "onProgress");
        JSONObject opts = RhinoBridge.toJsonObject(optsRaw);
        String method = opts != null ? opts.optString("method", "GET").trim().toUpperCase(Locale.ROOT) : "GET";
        if (method.isEmpty()) method = "GET";
        JSONObject headers = opts != null ? opts.optJSONObject("headers") : null;
        String bodyStr = (opts != null && opts.has("body") && !opts.isNull("body"))
                ? normalizeBody(opts.opt("body")) : null;
        int connectMs = opts != null ? opts.optInt("connectTimeoutMs", 15_000) : 15_000;
        int readMs = opts != null ? opts.optInt("readTimeoutMs", 60_000) : 60_000;
        boolean followRedirects = opts == null || opts.optBoolean("followRedirects", true);
        boolean uniqueName = opts != null && opts.optBoolean("uniqueName", false);
        boolean overwrite = opts == null || opts.optBoolean("overwrite", !uniqueName);
        boolean resume = opts != null && opts.optBoolean("resume", false);
        boolean hasExplicitScan = opts != null && opts.has("scanMedia");
        boolean scanMedia = opts != null && opts.optBoolean("scanMedia", true);

        HttpURLConnection conn = null;
        File partFile = null;
        boolean canceled = false;
        try {
            if (mHost.isStopped()) {
                return mHost.toJs(downloadError("脚本已停止", true));
            }

            File rawDest = new File(destPath.trim());
            boolean destIsDir = rawDest.isDirectory() || destPath.trim().endsWith("/");

            JSONObject reqHeaders = cloneHeaders(headers);
            long existingBytes = 0L;
            if (!destIsDir && resume) {
                File candidatePart = new File(rawDest.getAbsolutePath() + ".part");
                if (candidatePart.isFile() && candidatePart.length() > 0) {
                    existingBytes = candidatePart.length();
                    reqHeaders.put("Range", "bytes=" + existingBytes + "-");
                }
            }

            RedirectResult rr = openWithRedirects(method, urlStr.trim(), reqHeaders, connectMs, readMs, followRedirects);
            conn = rr.conn;
            if (bodyStr != null && ("POST".equals(method) || "PUT".equals(method))) {
                conn.setDoOutput(true);
                byte[] b = bodyStr.getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(b);
                }
            }

            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                out.put("ok", false);
                out.put("status", code);
                out.put("canceled", false);
                out.put("error", "HTTP " + code);
                return mHost.toJs(out);
            }

            boolean append = (code == 206 && existingBytes > 0);
            if (!append) existingBytes = 0L;

            String contentType = conn.getContentType();
            String contentDisp = conn.getHeaderField("Content-Disposition");
            long contentLen = conn.getContentLengthLong();
            long total = -1L;
            if (append) {
                long crTotal = parseContentRangeTotal(conn.getHeaderField("Content-Range"));
                total = crTotal > 0 ? crTotal : (contentLen > 0 ? existingBytes + contentLen : -1L);
            } else if (contentLen > 0) {
                total = contentLen;
            }

            File finalFile;
            if (destIsDir) {
                String fname = resolveFileName(contentDisp, rr.finalUrl, contentType);
                finalFile = new File(rawDest, fname);
            } else {
                finalFile = rawDest;
            }
            if (uniqueName || (!overwrite && finalFile.exists())) {
                finalFile = makeUniqueFile(finalFile);
            }
            File parent = finalFile.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                return mHost.toJs(downloadError("无法创建目录: " + parent.getAbsolutePath(), false));
            }

            partFile = new File(finalFile.getAbsolutePath() + ".part");
            long downloaded = append ? existingBytes : 0L;
            long startMs = System.currentTimeMillis();
            long lastNotifyMs = startMs;
            long lastNotifyBytes = downloaded;
            long smoothedSpeed = 0L;

            // Emit initial progress right after headers arrive so UI immediately learns total size.
            if (onProgress != null) {
                boolean keepGoing = invokeProgressCallback(onProgress, downloaded, total, 0L);
                if (!keepGoing || mHost.isStopped()) {
                    return mHost.toJs(downloadError("下载已取消", true));
                }
            }

            try (InputStream is = new BufferedInputStream(conn.getInputStream(), 32 * 1024);
                 OutputStream fos = new BufferedOutputStream(new FileOutputStream(partFile, append), 32 * 1024)) {
                byte[] buf = new byte[32 * 1024];
                int n;
                while ((n = is.read(buf)) != -1) {
                    if (mHost.isStopped()) {
                        canceled = true;
                        break;
                    }
                    fos.write(buf, 0, n);
                    downloaded += n;

                    if (onProgress != null) {
                        long now = System.currentTimeMillis();
                        long dt = now - lastNotifyMs;
                        if (dt >= PROGRESS_THROTTLE_MS || (total > 0 && downloaded >= total)) {
                            long instSpeed = dt > 0 ? ((downloaded - lastNotifyBytes) * 1000L / dt) : 0L;
                            smoothedSpeed = smoothedSpeed == 0L ? instSpeed : ((smoothedSpeed * 6L + instSpeed * 4L) / 10L);
                            lastNotifyMs = now;
                            lastNotifyBytes = downloaded;
                            boolean keepGoing = invokeProgressCallback(onProgress, downloaded, total, smoothedSpeed);
                            if (!keepGoing || mHost.isStopped()) {
                                canceled = true;
                                break;
                            }
                        }
                    }
                }
                fos.flush();
            }

            if (canceled) {
                if (!resume && partFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    partFile.delete();
                }
                return mHost.toJs(downloadError("下载已取消", true));
            }

            if (finalFile.exists() && overwrite) {
                //noinspection ResultOfMethodCallIgnored
                finalFile.delete();
            }
            if (!partFile.renameTo(finalFile)) {
                // Cross-filesystem fallback copy
                copyFile(partFile, finalFile);
                //noinspection ResultOfMethodCallIgnored
                partFile.delete();
            }

            if (onProgress != null) {
                long totalElapsed = Math.max(1L, System.currentTimeMillis() - startMs);
                long finalSpeed = smoothedSpeed > 0 ? smoothedSpeed : ((downloaded - (append ? existingBytes : 0L)) * 1000L / totalElapsed);
                invokeProgressCallback(onProgress, downloaded, total > 0 ? total : downloaded, finalSpeed);
            }

            String abs = finalFile.getAbsolutePath();
            boolean shouldScan = hasExplicitScan
                    ? scanMedia
                    : (abs.startsWith("/sdcard/") || abs.startsWith("/storage/emulated/"));
            if (shouldScan) {
                try {
                    MediaScannerConnection.scanFile(mHost.context, new String[]{abs}, null, null);
                } catch (Throwable ignored) {
                }
            }

            out.put("ok", true);
            out.put("status", code);
            out.put("path", abs);
            out.put("fileName", finalFile.getName());
            out.put("size", finalFile.length());
            out.put("total", total > 0 ? total : finalFile.length());
            out.put("contentType", contentType == null ? "" : contentType);
            out.put("canceled", false);
            out.put("error", "");
            return mHost.toJs(out);
        } catch (Throwable t) {
            if (!resume && partFile != null && partFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                partFile.delete();
            }
            boolean stopped = canceled || mHost.isStopped();
            if (!stopped) mHost.log("net.download error: " + t.getMessage());
            return mHost.toJs(downloadError(stopped ? "下载已取消" : String.valueOf(t.getMessage()), stopped));
        } finally {
            if (conn != null) {
                mHost.untrackConnection(conn);
                conn.disconnect();
            }
        }
    }

    // =========================================================================
    // Android System DownloadManager Wrapper
    // =========================================================================

    /**
     * Enqueues a download into Android's system {@link DownloadManager} (saving under
     * {@code /sdcard/Download/<subPath>}). Returns the numeric download ID (> 0) or {@code 0} on failure.
     */
    public long systemDownload(String urlStr, Object optsRaw) {
        if (urlStr == null || urlStr.trim().isEmpty()) return 0L;
        try {
            DownloadManager dm = (DownloadManager) mHost.context.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) return 0L;
            JSONObject opts = RhinoBridge.toJsonObject(optsRaw);
            String subPath = opts != null ? opts.optString("subPath", "").trim() : "";
            if (subPath.isEmpty()) {
                String fname = opts != null ? opts.optString("fileName", "").trim() : "";
                if (fname.isEmpty()) fname = resolveFileName(null, urlStr, null);
                subPath = fname;
            }
            String title = opts != null ? opts.optString("title", "").trim() : "";
            if (title.isEmpty()) {
                int slash = subPath.lastIndexOf('/');
                title = slash >= 0 ? subPath.substring(slash + 1) : subPath;
            }
            String mimeType = opts != null ? opts.optString("mimeType", "").trim() : "";
            if (mimeType.isEmpty()) mimeType = guessMime(subPath);
            int visibility = opts != null
                    ? opts.optInt("notificationVisibility", DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    : DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED;

            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(urlStr.trim()));
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, subPath);
            req.setTitle(title);
            if (!mimeType.isEmpty()) req.setMimeType(mimeType);
            req.setNotificationVisibility(visibility);

            JSONObject headers = opts != null ? opts.optJSONObject("headers") : null;
            if (headers != null) {
                Iterator<String> it = headers.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    req.addRequestHeader(k, headers.optString(k, ""));
                }
            }
            return dm.enqueue(req);
        } catch (Throwable t) {
            mHost.log("net.systemDownload error: " + t.getMessage());
            return 0L;
        }
    }

    /** Queries one or more Android {@link DownloadManager} IDs. Returns JS object keyed by string ID. */
    public Object querySystemDownload(Object idOrIds) {
        JSONObject out = new JSONObject();
        try {
            DownloadManager dm = (DownloadManager) mHost.context.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) return mHost.toJs(out);
            long[] ids = toLongIds(idOrIds);
            if (ids.length == 0) return mHost.toJs(out);
            DownloadManager.Query q = new DownloadManager.Query();
            q.setFilterById(ids);
            try (Cursor c = dm.query(q)) {
                if (c != null) {
                    int iId = c.getColumnIndex(DownloadManager.COLUMN_ID);
                    int iStatus = c.getColumnIndex(DownloadManager.COLUMN_STATUS);
                    int iDown = c.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR);
                    int iTotal = c.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES);
                    int iUri = c.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI);
                    int iReason = c.getColumnIndex(DownloadManager.COLUMN_REASON);
                    while (c.moveToNext()) {
                        long id = c.getLong(iId);
                        int st = c.getInt(iStatus);
                        JSONObject row = new JSONObject();
                        row.put("id", id);
                        row.put("status", st);
                        row.put("statusText", dmStatusText(st));
                        row.put("downloaded", c.getLong(iDown));
                        row.put("total", c.getLong(iTotal));
                        row.put("localUri", iUri >= 0 ? (c.getString(iUri) == null ? "" : c.getString(iUri)) : "");
                        row.put("reason", iReason >= 0 ? c.getInt(iReason) : 0);
                        out.put(String.valueOf(id), row);
                    }
                }
            }
        } catch (Throwable t) {
            mHost.log("net.querySystemDownload error: " + t.getMessage());
        }
        return mHost.toJs(out);
    }

    /** Cancels and removes one or more Android {@link DownloadManager} downloads. */
    public int cancelSystemDownload(Object idOrIds) {
        try {
            DownloadManager dm = (DownloadManager) mHost.context.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) return 0;
            long[] ids = toLongIds(idOrIds);
            return ids.length == 0 ? 0 : dm.remove(ids);
        } catch (Throwable t) {
            mHost.log("net.cancelSystemDownload error: " + t.getMessage());
            return 0;
        }
    }

    // =========================================================================
    // Multipart Upload & Diagnostics
    // =========================================================================

    public String upload(String urlStr, String filePath) {
        return upload(urlStr, filePath, "file", null, null);
    }

    public String upload(String urlStr, String filePath, String fileField) {
        return upload(urlStr, filePath, fileField, null, null);
    }

    public String upload(String urlStr, String filePath, String fileField, Object formFields) {
        return upload(urlStr, filePath, fileField, formFields, null);
    }

    /** Uploads a local file using {@code multipart/form-data}. Returns raw HTTP response body. */
    public String upload(String urlStr, String filePath, String fileField, Object formFields, Object headers) {
        if (filePath == null || filePath.trim().isEmpty()) return "";
        File file = new File(filePath);
        if (!file.exists()) {
            mHost.log("net.upload file not found: " + filePath);
            return "";
        }
        String field = (fileField == null || fileField.trim().isEmpty()) ? "file" : fileField.trim();
        String boundary = "----ShortcutX" + System.nanoTime();
        String lineEnd = "\r\n";
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            mHost.trackConnection(conn);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(60_000);
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);

            JSONObject hObj = RhinoBridge.toJsonObject(headers);
            if (hObj != null) {
                Iterator<String> keys = hObj.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    conn.setRequestProperty(k, hObj.optString(k, ""));
                }
            }
            JSONObject fObj = RhinoBridge.toJsonObject(formFields);
            try (DataOutputStream dos = new DataOutputStream(conn.getOutputStream())) {
                if (fObj != null) {
                    Iterator<String> keys = fObj.keys();
                    while (keys.hasNext()) {
                        String k = keys.next();
                        dos.writeBytes("--" + boundary + lineEnd);
                        dos.writeBytes("Content-Disposition: form-data; name=\"" + k + "\"" + lineEnd + lineEnd);
                        dos.write(fObj.optString(k, "").getBytes(StandardCharsets.UTF_8));
                        dos.writeBytes(lineEnd);
                    }
                }
                dos.writeBytes("--" + boundary + lineEnd);
                dos.write(("Content-Disposition: form-data; name=\"" + field + "\"; filename=\"" + file.getName() + "\"" + lineEnd)
                        .getBytes(StandardCharsets.UTF_8));
                dos.writeBytes("Content-Type: " + guessMime(file.getName()) + lineEnd + lineEnd);
                try (FileInputStream fis = new FileInputStream(file)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = fis.read(buf)) != -1) {
                        dos.write(buf, 0, n);
                    }
                }
                dos.writeBytes(lineEnd + "--" + boundary + "--" + lineEnd);
                dos.flush();
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            return readBoundedUtf8(is);
        } catch (Throwable t) {
            mHost.log("net.upload error: " + t.getMessage());
            return "";
        } finally {
            if (conn != null) {
                mHost.untrackConnection(conn);
                conn.disconnect();
            }
        }
    }

    public boolean ping(String host) {
        if (host == null || host.trim().isEmpty()) return false;
        RootShell.Result r = RootShell.exec(false, "ping -c 1 -W 2 " + RootShell.quote(host.trim()),
                5000L, mHost.processTracker());
        return r.isOk();
    }

    public boolean isAvailable() {
        try {
            ConnectivityManager cm = (ConnectivityManager) mHost.context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network net = cm.getActiveNetwork();
            if (net == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public String type() {
        try {
            ConnectivityManager cm = (ConnectivityManager) mHost.context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return "none";
            Network net = cm.getActiveNetwork();
            if (net == null) return "none";
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            if (caps == null) return "none";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "wifi";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return "mobile";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "ethernet";
            return "other";
        } catch (Throwable ignored) {
            return "none";
        }
    }

    public String ip() {
        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            while (nics != null && nics.hasMoreElements()) {
                NetworkInterface nic = nics.nextElement();
                if (!nic.isUp() || nic.isLoopback()) continue;
                Enumeration<InetAddress> addrs = nic.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!a.isLoopbackAddress() && a instanceof Inet4Address) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable t) {
            mHost.log("net.ip error: " + t.getMessage());
        }
        return "";
    }

    public String wifiSsid() {
        String out = mHost.shell("dumpsys wifi | grep -m 1 'SSID:'");
        int idx = out.indexOf("SSID:");
        if (idx >= 0) {
            String rest = out.substring(idx + 5).trim();
            int comma = rest.indexOf(',');
            if (comma > 0) rest = rest.substring(0, comma);
            return rest.replace("\"", "").trim();
        }
        return "";
    }

    /** Parses a URL into a native JS object {@code { scheme, host, port, path, query }}. */
    public Object parseUrl(String urlStr) {
        JSONObject p = new JSONObject();
        try {
            Uri u = Uri.parse(urlStr == null ? "" : urlStr);
            p.put("scheme", u.getScheme() == null ? "" : u.getScheme());
            p.put("host", u.getHost() == null ? "" : u.getHost());
            p.put("port", u.getPort());
            p.put("path", u.getPath() == null ? "" : u.getPath());
            p.put("query", u.getQuery() == null ? "" : u.getQuery());
        } catch (Throwable ignored) {
        }
        return mHost.toJs(p);
    }

    // =========================================================================
    // Internal HTTP & File Helpers
    // =========================================================================

    private static final class RedirectResult {
        final HttpURLConnection conn;
        final String finalUrl;

        RedirectResult(HttpURLConnection conn, String finalUrl) {
            this.conn = conn;
            this.finalUrl = finalUrl;
        }
    }

    private JSONObject requestInternal(String method, String urlStr, String body, Object headersRaw,
                                       int connectMs, int readMs, boolean followRedirects) {
        HttpURLConnection conn = null;
        try {
            JSONObject headers = RhinoBridge.toJsonObject(headersRaw);
            if ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method)) {
                headers = cloneHeaders(headers);
                if (!hasHeaderIgnoreCase(headers, "Content-Type")) {
                    headers.put("Content-Type", "application/json; charset=UTF-8");
                }
            }
            RedirectResult rr = openWithRedirects(method, urlStr, headers, connectMs, readMs, followRedirects);
            conn = rr.conn;
            if (body != null && ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method)
                    || "DELETE".equals(method))) {
                conn.setDoOutput(true);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String respBody = readBoundedUtf8(is);

            JSONObject out = new JSONObject();
            out.put("ok", code >= 200 && code < 300);
            out.put("status", code);
            out.put("finalUrl", rr.finalUrl);
            out.put("headers", extractHeaders(conn));
            out.put("setCookies", extractSetCookies(conn));
            out.put("body", respBody);
            out.put("error", code >= 200 && code < 300 ? "" : ("HTTP " + code));
            return out;
        } catch (Throwable t) {
            mHost.log("net." + method.toLowerCase(Locale.ROOT) + " error: " + t.getMessage());
            return errorResponse(t.getMessage());
        } finally {
            if (conn != null) {
                mHost.untrackConnection(conn);
                conn.disconnect();
            }
        }
    }

    private RedirectResult openWithRedirects(String method, String urlStr, JSONObject headers,
                                             int connectMs, int readMs, boolean followRedirects) throws Exception {
        String current = urlStr;
        String currentMethod = method;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            URL url = new URL(current);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            mHost.trackConnection(conn);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod(currentMethod);
            conn.setConnectTimeout(Math.max(1000, connectMs));
            conn.setReadTimeout(Math.max(1000, readMs));
            if (headers != null) {
                Iterator<String> keys = headers.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    conn.setRequestProperty(k, headers.optString(k, ""));
                }
            }
            // Only probe response code automatically when method has no body (GET/HEAD) and redirects enabled.
            if (!followRedirects || "POST".equals(currentMethod) || "PUT".equals(currentMethod)
                    || "PATCH".equals(currentMethod)) {
                return new RedirectResult(conn, current);
            }
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                mHost.untrackConnection(conn);
                conn.disconnect();
                if (loc == null || loc.trim().isEmpty()) {
                    throw new IllegalStateException("重定向缺少 Location 头");
                }
                current = new URL(url, loc.trim()).toString();
                if (code == 303) currentMethod = "GET";
                continue;
            }
            return new RedirectResult(conn, current);
        }
        throw new IllegalStateException("重定向次数过多 (> " + MAX_REDIRECTS + ")");
    }

    private boolean invokeProgressCallback(Function fn, long downloaded, long total, long speedBps) {
        try {
            org.mozilla.javascript.Context cx = org.mozilla.javascript.Context.getCurrentContext();
            if (cx == null || mHost.scope == null) return true;
            JSONObject ev = new JSONObject();
            ev.put("downloaded", downloaded);
            ev.put("total", total);
            int pct = (total > 0) ? (int) Math.min(100L, (downloaded * 100L) / total) : -1;
            ev.put("percent", pct);
            ev.put("speedBps", Math.max(0L, speedBps));
            Object ret = fn.call(cx, mHost.scope, mHost.scope, new Object[]{mHost.toJs(ev)});
            return !(ret instanceof Boolean && !((Boolean) ret));
        } catch (Throwable t) {
            mHost.log("net.download onProgress error: " + t.getMessage());
            return true;
        }
    }

    private boolean invokeProbeProgressCallback(Function fn, int done, int total, int index, JSONObject result) {
        try {
            org.mozilla.javascript.Context cx = org.mozilla.javascript.Context.getCurrentContext();
            if (cx == null || mHost.scope == null) return true;
            JSONObject ev = new JSONObject();
            ev.put("done", done);
            ev.put("total", total);
            ev.put("index", index);
            ev.put("result", result);
            Object ret = fn.call(cx, mHost.scope, mHost.scope, new Object[]{mHost.toJs(ev)});
            return !(ret instanceof Boolean && !((Boolean) ret));
        } catch (Throwable t) {
            mHost.log("net.probeAll onProgress error: " + t.getMessage());
            return true;
        }
    }

    private static Function extractJsFunction(Object optsRaw, String key) {
        if (!(optsRaw instanceof Scriptable)) return null;
        Scriptable sc = (Scriptable) optsRaw;
        Object val = sc.get(key, sc);
        return val instanceof Function ? (Function) val : null;
    }

    private static String normalizeBody(Object body) {
        if (RhinoBridge.isNullOrUndefined(body)) return "";
        if (body instanceof CharSequence) return body.toString();
        Object jsonVal = RhinoBridge.toJsonValue(body, 0);
        return jsonVal == null ? "" : jsonVal.toString();
    }

    private static JSONObject cloneHeaders(JSONObject src) {
        JSONObject copy = new JSONObject();
        if (src != null) {
            Iterator<String> it = src.keys();
            while (it.hasNext()) {
                String k = it.next();
                try {
                    copy.put(k, src.optString(k, ""));
                } catch (Throwable ignored) {
                }
            }
        }
        return copy;
    }

    private static boolean hasHeaderIgnoreCase(JSONObject headers, String name) {
        if (headers == null) return false;
        Iterator<String> it = headers.keys();
        while (it.hasNext()) {
            if (name.equalsIgnoreCase(it.next())) return true;
        }
        return false;
    }

    private static JSONObject extractHeaders(HttpURLConnection conn) {
        JSONObject obj = new JSONObject();
        try {
            Map<String, List<String>> fields = conn.getHeaderFields();
            if (fields != null) {
                for (Map.Entry<String, List<String>> e : fields.entrySet()) {
                    if (e.getKey() == null || e.getValue() == null || e.getValue().isEmpty()) continue;
                    String key = e.getKey().toLowerCase(Locale.ROOT);
                    String joined = String.join(", ", e.getValue());
                    obj.put(key, joined);
                }
            }
        } catch (Throwable ignored) {
        }
        return obj;
    }

    private static JSONArray extractSetCookies(HttpURLConnection conn) {
        JSONArray arr = new JSONArray();
        try {
            Map<String, List<String>> fields = conn.getHeaderFields();
            if (fields != null) {
                for (Map.Entry<String, List<String>> e : fields.entrySet()) {
                    if (e.getKey() != null && "set-cookie".equalsIgnoreCase(e.getKey()) && e.getValue() != null) {
                        for (String v : e.getValue()) {
                            if (v != null && !v.isEmpty()) arr.put(v);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return arr;
    }

    private static String readBoundedUtf8(InputStream is) throws Exception {
        if (is == null) return "";
        try (InputStream in = is; ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16 * 1024];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                int remain = MAX_TEXT_BODY_BYTES - total;
                if (remain <= 0) break;
                int toWrite = Math.min(n, remain);
                bos.write(buf, 0, toWrite);
                total += toWrite;
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static long parseContentRangeTotal(String contentRange) {
        if (contentRange == null) return -1L;
        Matcher m = CONTENT_RANGE_TOTAL.matcher(contentRange);
        if (m.find()) {
            try {
                return Long.parseLong(m.group(1));
            } catch (Throwable ignored) {
            }
        }
        return -1L;
    }

    private static String resolveFileName(String contentDisposition, String urlStr, String contentType) {
        if (contentDisposition != null && !contentDisposition.isEmpty()) {
            Matcher m = CONTENT_DISPOSITION_FILENAME.matcher(contentDisposition);
            if (m.find()) {
                try {
                    String decoded = URLDecoder.decode(m.group(1).trim(), "UTF-8");
                    String safe = sanitizeFileName(decoded);
                    if (!safe.isEmpty()) return safe;
                } catch (Throwable ignored) {
                }
            }
        }
        try {
            String path = Uri.parse(urlStr).getLastPathSegment();
            if (path != null && !path.trim().isEmpty()) {
                String safe = sanitizeFileName(path.trim());
                if (!safe.isEmpty()) {
                    if (!safe.contains(".") && contentType != null) {
                        safe += extensionFromMime(contentType);
                    }
                    return safe;
                }
            }
        } catch (Throwable ignored) {
        }
        return "download_" + System.currentTimeMillis() + extensionFromMime(contentType);
    }

    private static String sanitizeFileName(String name) {
        return name.replaceAll("[\\\\/:*?\"<>|\\r\\n]", "_").trim();
    }

    private static File makeUniqueFile(File target) {
        if (!target.exists()) return target;
        File parent = target.getParentFile();
        String name = target.getName();
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i <= 999; i++) {
            File cand = new File(parent, stem + " (" + i + ")" + ext);
            if (!cand.exists()) return cand;
        }
        return new File(parent, stem + "_" + System.currentTimeMillis() + ext);
    }

    private static void copyFile(File src, File dst) throws Exception {
        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            out.flush();
        }
    }

    private static long[] toLongIds(Object raw) {
        if (RhinoBridge.isNullOrUndefined(raw)) return new long[0];
        if (raw instanceof Number) {
            long v = ((Number) raw).longValue();
            return v > 0 ? new long[]{v} : new long[0];
        }
        JSONArray arr = RhinoBridge.toJsonArray(raw);
        List<Long> list = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            long v = arr.optLong(i, -1L);
            if (v > 0) list.add(v);
        }
        long[] out = new long[list.size()];
        for (int i = 0; i < list.size(); i++) out[i] = list.get(i);
        return out;
    }

    private static String dmStatusText(int status) {
        switch (status) {
            case DownloadManager.STATUS_PENDING: return "pending";
            case DownloadManager.STATUS_RUNNING: return "running";
            case DownloadManager.STATUS_PAUSED: return "paused";
            case DownloadManager.STATUS_SUCCESSFUL: return "successful";
            case DownloadManager.STATUS_FAILED: return "failed";
            default: return "unknown";
        }
    }

    private static JSONObject errorResponse(String err) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("status", 0);
            o.put("finalUrl", "");
            o.put("headers", new JSONObject());
            o.put("setCookies", new JSONArray());
            o.put("body", "");
            o.put("error", err == null ? "" : err);
        } catch (Throwable ignored) {
        }
        return o;
    }

    private static JSONObject downloadError(String err, boolean canceled) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("status", 0);
            o.put("path", "");
            o.put("fileName", "");
            o.put("size", 0);
            o.put("total", 0);
            o.put("contentType", "");
            o.put("canceled", canceled);
            o.put("error", err == null ? "" : err);
        } catch (Throwable ignored) {
        }
        return o;
    }

    private static String extensionFromMime(String mime) {
        if (mime == null) return "";
        String m = mime.toLowerCase(Locale.ROOT);
        if (m.contains("video/mp4")) return ".mp4";
        if (m.contains("video/webm")) return ".webm";
        if (m.contains("image/jpeg")) return ".jpg";
        if (m.contains("image/png")) return ".png";
        if (m.contains("image/webp")) return ".webp";
        if (m.contains("image/gif")) return ".gif";
        if (m.contains("audio/mpeg")) return ".mp3";
        if (m.contains("application/pdf")) return ".pdf";
        if (m.contains("application/zip")) return ".zip";
        return "";
    }

    private static String guessMime(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".txt") || lower.endsWith(".log")) return "text/plain";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".pdf")) return "application/pdf";
        return "application/octet-stream";
    }
}
