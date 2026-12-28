package com.lilinnan.shortcutx.api;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Random;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure utility functions (time, random, crypto/encoding, regex, formatting) exposed as {@code api.util}.
 */
public final class UtilApi {

    private final Random mRandom = new Random();

    public UtilApi() {
    }

    public long now() {
        return System.currentTimeMillis();
    }

    public String dateTime() {
        return dateTime("yyyy-MM-dd HH:mm:ss");
    }

    public String dateTime(String format) {
        try {
            String fmt = (format == null || format.isEmpty()) ? "yyyy-MM-dd HH:mm:ss" : format;
            return new SimpleDateFormat(fmt, Locale.getDefault()).format(new Date());
        } catch (Throwable t) {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(new Date());
        }
    }

    public String uuid() {
        return UUID.randomUUID().toString();
    }

    public int randomInt(int min, int max) {
        if (max <= min) return min;
        return min + mRandom.nextInt(max - min + 1);
    }

    public String hash(String algorithm, String text) {
        try {
            String algo = (algorithm == null || algorithm.isEmpty()) ? "SHA-256" : algorithm;
            MessageDigest md = MessageDigest.getInstance(algo);
            byte[] digest = md.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b));
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    public String base64Encode(String text) {
        return Base64.encodeToString((text == null ? "" : text).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    public String base64Decode(String b64) {
        try {
            return new String(Base64.decode(b64 == null ? "" : b64, Base64.DEFAULT), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    public String urlEncode(String text) {
        try {
            return URLEncoder.encode(text == null ? "" : text, "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    public String urlDecode(String text) {
        try {
            return URLDecoder.decode(text == null ? "" : text, "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    public String regexMatch(String pattern, String text) {
        try {
            Matcher m = Pattern.compile(pattern).matcher(text == null ? "" : text);
            return m.find() ? m.group(0) : "";
        } catch (Throwable t) {
            return "";
        }
    }

    public String regexReplace(String pattern, String replacement, String text) {
        try {
            return (text == null ? "" : text).replaceAll(pattern, replacement == null ? "" : replacement);
        } catch (Throwable t) {
            return text == null ? "" : text;
        }
    }

    public String jsonPretty(String jsonStr) {
        try {
            String trimmed = jsonStr == null ? "" : jsonStr.trim();
            if (trimmed.startsWith("[")) return new JSONArray(trimmed).toString(2);
            return new JSONObject(trimmed).toString(2);
        } catch (Throwable t) {
            return jsonStr == null ? "" : jsonStr;
        }
    }
}
