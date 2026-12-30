package com.lilinnan.shortcutx.api;

import com.lilinnan.shortcutx.ScriptApi;
import com.lilinnan.shortcutx.data.AiConfigStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * OpenAI-compatible LLM invocation exposed as {@code api.ai}.
 * Credentials are read from isolated {@link AiConfigStore} (not readable via {@code api.store}).
 */
public final class AiApi {

    private static final ScheduledExecutorService TIMEOUT_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "shortcutx-ai-timeout");
                t.setDaemon(true);
                return t;
            });

    private final ApiHost mHost;

    public AiApi(ApiHost host) {
        this.mHost = host;
    }

    public String chat(String prompt) {
        return chat(prompt, "");
    }

    public String chat(String prompt, String imagePath) {
        String apiKey = AiConfigStore.getApiKey(mHost.context);
        if (apiKey.isEmpty()) {
            return ScriptApi.AI_ERROR_PREFIX + "请先在「设置」中填入 API Key";
        }
        String url = AiConfigStore.getUrl(mHost.context);
        String model = AiConfigStore.getModel(mHost.context);
        String systemPrompt = AiConfigStore.getSystemPrompt(mHost.context);
        try {
            JSONObject payload = new JSONObject();
            payload.put("model", model);
            JSONArray msgs = new JSONArray();
            if (systemPrompt != null && !systemPrompt.trim().isEmpty()) {
                msgs.put(new JSONObject().put("role", "system").put("content", systemPrompt.trim()));
            }
            JSONObject userMsg = new JSONObject();
            userMsg.put("role", "user");

            if (imagePath != null && !imagePath.trim().isEmpty()) {
                String b64 = mHost.root.screen.imageToBase64(imagePath);
                JSONArray content = new JSONArray();
                content.put(new JSONObject().put("type", "text").put("text", prompt == null ? "" : prompt));
                content.put(new JSONObject().put("type", "image_url")
                        .put("image_url", new JSONObject().put("url", "data:image/png;base64," + b64)));
                userMsg.put("content", content);
            } else {
                userMsg.put("content", prompt == null ? "" : prompt);
            }
            msgs.put(userMsg);
            payload.put("messages", msgs);

            String headers = new JSONObject().put("Authorization", "Bearer " + apiKey).toString();
            int timeoutSec = AiConfigStore.getTimeoutSec(mHost.context);
            int connectMs = 15_000;
            int readMs = timeoutSec * 1000;
            int totalMs = connectMs + readMs;

            AiHttpResponse http = aiHttpRequest(url, payload.toString(), headers, connectMs, readMs, totalMs);
            if (http.error != null) {
                return ScriptApi.AI_ERROR_PREFIX + http.error;
            }
            try {
                JSONObject r = new JSONObject(http.body);
                if (r.has("error") && !r.has("choices")) {
                    JSONObject errObj = r.optJSONObject("error");
                    String errMsg = errObj != null ? errObj.optString("message", errObj.toString()) : String.valueOf(r.opt("error"));
                    return ScriptApi.AI_ERROR_PREFIX + "接口返回错误: " + errMsg;
                }
                return r.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content");
            } catch (Throwable pe) {
                mHost.log("ai.chat parse error: " + pe.getMessage());
                String snippet = http.body == null ? "" : http.body;
                if (snippet.length() > 200) snippet = snippet.substring(0, 200) + "…";
                return ScriptApi.AI_ERROR_PREFIX + "响应解析失败（非 OpenAI 兼容格式）: " + snippet;
            }
        } catch (Throwable t) {
            mHost.log("ai.chat error: " + t.getMessage());
            return ScriptApi.AI_ERROR_PREFIX + "请求构造失败: " + t.getMessage();
        }
    }

    private static final class AiHttpResponse {
        String body;
        String error;
    }

    private AiHttpResponse aiHttpRequest(String urlStr, String body, String headersJson,
                                         int connectMs, int readMs, int totalMs) {
        AiHttpResponse out = new AiHttpResponse();
        HttpURLConnection conn = null;
        ScheduledFuture<?> timeoutTask = null;
        final AtomicBoolean totalFired = new AtomicBoolean(false);
        final long t0 = System.currentTimeMillis();
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            mHost.trackConnection(conn);
            final HttpURLConnection connRef = conn;
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            if (headersJson != null && !headersJson.trim().isEmpty()) {
                JSONObject obj = new JSONObject(headersJson);
                Iterator<String> keys = obj.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    conn.setRequestProperty(k, obj.optString(k, ""));
                }
            }
            conn.setDoOutput(true);
            timeoutTask = TIMEOUT_SCHEDULER.schedule(() -> {
                totalFired.set(true);
                try { connRef.disconnect(); } catch (Throwable ignored) {}
            }, totalMs, TimeUnit.MILLISECONDS);

            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
                os.flush();
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String resp = "";
            if (is != null) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(line);
                    }
                }
                resp = sb.toString();
            }
            if (code < 200 || code >= 300) {
                String snippet = resp.length() > 300 ? resp.substring(0, 300) + "…" : resp;
                out.error = "接口返回 HTTP " + code + (snippet.isEmpty() ? "" : ": " + snippet);
            } else {
                out.body = resp;
            }
        } catch (Throwable t) {
            long elapsed = System.currentTimeMillis() - t0;
            if (totalFired.get()) {
                out.error = "AI 请求超时（超过总上限 " + (totalMs / 1000) + " 秒，已等待 " + (elapsed / 1000) + " 秒）";
            } else if (t instanceof SocketTimeoutException) {
                if (elapsed < connectMs + 800) {
                    out.error = "AI 连接超时（" + (connectMs / 1000) + " 秒内无法连接到接口地址）";
                } else {
                    out.error = "AI 响应超时（等待 " + (readMs / 1000) + " 秒仍未收到响应，可在设置中调大超时时间）";
                }
            } else {
                out.error = "网络异常: " + t.getMessage();
            }
            mHost.log("ai.chat http error: " + out.error);
        } finally {
            if (timeoutTask != null) timeoutTask.cancel(false);
            if (conn != null) {
                mHost.untrackConnection(conn);
                conn.disconnect();
            }
        }
        return out;
    }
}
