package com.lilinnan.shortcutx.api;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.Base64;
import java.util.Date;
import java.util.Locale;
import java.util.Random;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure utility functions (time, random, crypto/encoding, regex, formatting) exposed as {@code api.util}.
 */
public final class UtilApi {

    private final Random mRandom = new Random();
    private final SecureRandom mSecureRandom = new SecureRandom();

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
        return Base64.getEncoder().encodeToString((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
    }

    public String base64Decode(String b64) {
        try {
            return new String(Base64.getMimeDecoder().decode(b64 == null ? "" : b64), StandardCharsets.UTF_8);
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

    /** Formats a byte count into a human-readable string (e.g. {@code "12.4 MB"}). */
    public String formatBytes(long bytes) {
        if (bytes < 0) return "0 B";
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024L * 1024L) return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    /** Formats a transfer rate in bytes/sec (e.g. {@code "8.4 MB/s"}). */
    public String formatSpeed(long bytesPerSec) {
        return formatBytes(Math.max(0L, bytesPerSec)) + "/s";
    }

    /** Computes the raw SHA-256 digest of {@code text} and returns it as standard Base64 (no wrap). */
    public String sha256Base64(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(digest);
        } catch (Throwable t) {
            return "";
        }
    }

    /** Generates {@code length} cryptographically secure random bytes encoded as Base64 (no wrap). */
    public String randomBytesBase64(int length) {
        if (length <= 0) return "";
        byte[] buf = new byte[Math.min(length, 4096)];
        mSecureRandom.nextBytes(buf);
        return Base64.getEncoder().encodeToString(buf);
    }

    /** Encrypts UTF-8 {@code plaintext} using AES/GCM/NoPadding (128-bit tag), returning Base64 ciphertext. */
    public String aesGcmEncrypt(String plaintext, String keyBase64, String ivBase64) {
        try {
            byte[] key = Base64.getMimeDecoder().decode(keyBase64 == null ? "" : keyBase64);
            byte[] iv = Base64.getMimeDecoder().decode(ivBase64 == null ? "" : ivBase64);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            byte[] out = cipher.doFinal((plaintext == null ? "" : plaintext).getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(out);
        } catch (Throwable t) {
            throw new RuntimeException("aesGcmEncrypt failed: " + t.getMessage(), t);
        }
    }

    /** Decrypts Base64 ciphertext using AES/CBC/PKCS5Padding and returns the UTF-8 plaintext string. */
    public String aesCbcDecrypt(String cipherBase64, String keyBase64, String ivBase64) {
        try {
            byte[] data = Base64.getMimeDecoder().decode(cipherBase64 == null ? "" : cipherBase64);
            byte[] key = Base64.getMimeDecoder().decode(keyBase64 == null ? "" : keyBase64);
            byte[] iv = Base64.getMimeDecoder().decode(ivBase64 == null ? "" : ivBase64);
            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            byte[] plain = cipher.doFinal(data);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            throw new RuntimeException("aesCbcDecrypt failed: " + t.getMessage(), t);
        }
    }
}
