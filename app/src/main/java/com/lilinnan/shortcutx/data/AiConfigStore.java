package com.lilinnan.shortcutx.data;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Isolated storage for AI configuration (OpenAI-compatible endpoint & API key).
 * Intentionally separated from `shortcutx_kv` so user JS scripts calling `api.storeGet()`
 * can NEVER read the API key or settings.
 */
public final class AiConfigStore {

    private static final String PREF = "shortcutx_ai_config";
    private static final String KEY_URL = "api_url";
    private static final String KEY_API_KEY = "api_key";
    private static final String KEY_MODEL = "model";
    private static final String KEY_SYSTEM_PROMPT = "system_prompt";
    private static final String KEY_TIMEOUT_SEC = "timeout_sec";

    public static final String DEFAULT_URL = "https://api.openai.com/v1/chat/completions";
    public static final String DEFAULT_MODEL = "gpt-4o-mini";
    public static final int DEFAULT_TIMEOUT_SEC = 120;
    public static final int MIN_TIMEOUT_SEC = 10;
    public static final int MAX_TIMEOUT_SEC = 600;

    private AiConfigStore() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static String getUrl(Context context) {
        String v = prefs(context).getString(KEY_URL, DEFAULT_URL);
        return (v == null || v.trim().isEmpty()) ? DEFAULT_URL : v.trim();
    }

    public static String getApiKey(Context context) {
        String v = prefs(context).getString(KEY_API_KEY, "");
        return v == null ? "" : v.trim();
    }

    public static String getModel(Context context) {
        String v = prefs(context).getString(KEY_MODEL, DEFAULT_MODEL);
        return (v == null || v.trim().isEmpty()) ? DEFAULT_MODEL : v.trim();
    }

    public static String getSystemPrompt(Context context) {
        String v = prefs(context).getString(KEY_SYSTEM_PROMPT, "");
        return v == null ? "" : v.trim();
    }

    /** AI 请求的响应等待/总超时上限（秒），默认 120，可在设置中调整。 */
    public static int getTimeoutSec(Context context) {
        int v = prefs(context).getInt(KEY_TIMEOUT_SEC, DEFAULT_TIMEOUT_SEC);
        return Math.max(MIN_TIMEOUT_SEC, Math.min(MAX_TIMEOUT_SEC, v));
    }

    public static void setTimeoutSec(Context context, int sec) {
        int v = Math.max(MIN_TIMEOUT_SEC, Math.min(MAX_TIMEOUT_SEC, sec));
        prefs(context).edit().putInt(KEY_TIMEOUT_SEC, v).apply();
    }

    public static void save(Context context, String url, String apiKey, String model, String systemPrompt) {
        prefs(context).edit()
                .putString(KEY_URL, url == null ? DEFAULT_URL : url.trim())
                .putString(KEY_API_KEY, apiKey == null ? "" : apiKey.trim())
                .putString(KEY_MODEL, model == null ? DEFAULT_MODEL : model.trim())
                .putString(KEY_SYSTEM_PROMPT, systemPrompt == null ? "" : systemPrompt.trim())
                .apply();
    }
}
