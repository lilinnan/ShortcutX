package com.lilinnan.shortcutx.api;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;

import com.lilinnan.shortcutx.dialog.RhinoBridge;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.Locale;

/**
 * HTTP requests and network diagnostics exposed as {@code api.net}.
 * {@code headers}, {@code formFields}, and {@code body} accept either native JS objects or strings.
 */
public final class NetApi {

    private final ApiHost mHost;

    public NetApi(ApiHost host) {
        this.mHost = host;
    }

    public String get(String urlStr) {
        return get(urlStr, null);
    }

    public String get(String urlStr, Object headers) {
        return httpRequest("GET", urlStr, null, headers);
    }

    public String post(String urlStr, Object body) {
        return post(urlStr, body, null);
    }

    public String post(String urlStr, Object body, Object headers) {
        String bodyStr;
        if (RhinoBridge.isNullOrUndefined(body)) {
            bodyStr = "";
        } else if (body instanceof CharSequence) {
            bodyStr = body.toString();
        } else {
            Object jsonVal = RhinoBridge.toJsonValue(body, 0);
            bodyStr = jsonVal == null ? "" : jsonVal.toString();
        }
        return httpRequest("POST", urlStr, bodyStr, headers);
    }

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
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(60000);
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
            if (is == null) return "";
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            mHost.log("net.upload error: " + t.getMessage());
            return "";
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public boolean ping(String host) {
        if (host == null || host.trim().isEmpty()) return false;
        String safe = host.replace("'", "'\\''");
        String out = mHost.shell("ping -c 1 -W 2 '" + safe + "' >/dev/null 2>&1 && echo OK");
        return out.contains("OK");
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

    private String httpRequest(String method, String urlStr, String body, Object headers) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(20000);
            if ("POST".equals(method)) {
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            }
            JSONObject hObj = RhinoBridge.toJsonObject(headers);
            if (hObj != null) {
                Iterator<String> keys = hObj.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    conn.setRequestProperty(k, hObj.optString(k, ""));
                }
            }
            if (body != null && ("POST".equals(method) || "PUT".equals(method))) {
                conn.setDoOutput(true);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (is == null) return "";
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            mHost.log("net." + method.toLowerCase(Locale.ROOT) + " error: " + t.getMessage());
            return "";
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String guessMime(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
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
