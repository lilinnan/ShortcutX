package com.lilinnan.shortcutx.dialog;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.NativeArray;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;
import org.mozilla.javascript.Undefined;
import org.mozilla.javascript.Wrapper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Bidirectional zero-boilerplate bridge between Mozilla Rhino JS values
 * ({@link Scriptable}, {@link NativeArray}, primitives) and {@code org.json}
 * structures ({@link JSONObject}, {@link JSONArray}).
 *
 * <ul>
 *   <li>JS &rarr; Java: accepts JS objects/arrays, JSON strings, Java Maps/Lists,
 *       or existing {@code org.json} objects and normalizes them into {@code org.json}.</li>
 *   <li>Java &rarr; JS: converts {@link JSONObject} / {@link JSONArray} directly into native
 *       JS objects and arrays when invoked on a Rhino thread, eliminating {@code JSON.parse}
 *       boilerplate in user scripts.</li>
 * </ul>
 */
public final class RhinoBridge {

    private static final int MAX_DEPTH = 48;

    private RhinoBridge() {
    }

    public static boolean isNullOrUndefined(Object v) {
        return v == null
                || v == JSONObject.NULL
                || v == Scriptable.NOT_FOUND
                || v instanceof Undefined
                || v == Context.getUndefinedValue();
    }

    /** Converts any JS object / JSON string / Map into a {@link JSONObject} (never throws). */
    public static JSONObject toJsonObject(Object raw) {
        if (isNullOrUndefined(raw)) return null;
        if (raw instanceof Wrapper) raw = ((Wrapper) raw).unwrap();
        if (raw instanceof JSONObject) return (JSONObject) raw;
        if (raw instanceof CharSequence) {
            String s = raw.toString().trim();
            if (s.startsWith("{")) {
                try {
                    return new JSONObject(s);
                } catch (Throwable ignored) {
                }
            }
            return null;
        }
        Object converted = toJsonValue(raw, 0);
        return converted instanceof JSONObject ? (JSONObject) converted : null;
    }

    /** Converts any JS array / JSON array string / Java array / Collection into a {@link JSONArray}. */
    public static JSONArray toJsonArray(Object raw) {
        if (isNullOrUndefined(raw)) return new JSONArray();
        if (raw instanceof Wrapper) raw = ((Wrapper) raw).unwrap();
        if (raw instanceof JSONArray) return (JSONArray) raw;
        if (raw instanceof CharSequence) {
            String s = raw.toString().trim();
            if (s.startsWith("[")) {
                try {
                    return new JSONArray(s);
                } catch (Throwable ignored) {
                }
            }
            JSONArray single = new JSONArray();
            if (!s.isEmpty()) single.put(s);
            return single;
        }
        Object converted = toJsonValue(raw, 0);
        if (converted instanceof JSONArray) return (JSONArray) converted;
        JSONArray out = new JSONArray();
        if (converted != null && converted != JSONObject.NULL) out.put(converted);
        return out;
    }

    /** Converts any Rhino or Java value into an {@code org.json}-compatible value. */
    public static Object toJsonValue(Object raw, int depth) {
        if (isNullOrUndefined(raw) || depth > MAX_DEPTH) return JSONObject.NULL;
        if (raw instanceof Wrapper) {
            raw = ((Wrapper) raw).unwrap();
            if (isNullOrUndefined(raw)) return JSONObject.NULL;
        }
        if (raw instanceof Boolean || raw instanceof Integer || raw instanceof Long
                || raw instanceof Double || raw instanceof Float || raw instanceof String) {
            return raw;
        }
        if (raw instanceof Number) {
            double d = ((Number) raw).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) return 0;
            if (Math.abs(d - Math.rint(d)) < 1e-9 && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE) {
                long l = (long) Math.rint(d);
                if (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) return (int) l;
                return l;
            }
            return d;
        }
        if (raw instanceof CharSequence) {
            return raw.toString();
        }
        if (raw instanceof JSONObject || raw instanceof JSONArray) {
            return raw;
        }
        if (raw instanceof NativeArray) {
            NativeArray na = (NativeArray) raw;
            JSONArray arr = new JSONArray();
            long len = na.getLength();
            for (int i = 0; i < len; i++) {
                Object el = na.get(i, na);
                arr.put(toJsonValue(el, depth + 1));
            }
            return arr;
        }
        if (raw instanceof Scriptable) {
            Scriptable s = (Scriptable) raw;
            if (s instanceof org.mozilla.javascript.Function) {
                return JSONObject.NULL;
            }
            JSONObject obj = new JSONObject();
            Object[] ids = s.getIds();
            for (Object id : ids) {
                if (id == null) continue;
                String key = String.valueOf(id);
                Object val = (id instanceof Integer)
                        ? s.get((Integer) id, s)
                        : s.get(key, s);
                if (isNullOrUndefined(val) || val instanceof org.mozilla.javascript.Function) continue;
                try {
                    obj.put(key, toJsonValue(val, depth + 1));
                } catch (Throwable ignored) {
                }
            }
            return obj;
        }
        if (raw instanceof Object[]) {
            JSONArray arr = new JSONArray();
            for (Object el : (Object[]) raw) {
                arr.put(toJsonValue(el, depth + 1));
            }
            return arr;
        }
        if (raw instanceof Collection) {
            JSONArray arr = new JSONArray();
            for (Object el : (Collection<?>) raw) {
                arr.put(toJsonValue(el, depth + 1));
            }
            return arr;
        }
        if (raw instanceof Map) {
            JSONObject obj = new JSONObject();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) raw).entrySet()) {
                if (e.getKey() == null) continue;
                try {
                    obj.put(String.valueOf(e.getKey()), toJsonValue(e.getValue(), depth + 1));
                } catch (Throwable ignored) {
                }
            }
            return obj;
        }
        return String.valueOf(raw);
    }

    /** Extracts a string list from a JS array, JSON array, comma-separated string, or Java array. */
    public static List<String> toStringList(Object raw) {
        List<String> out = new ArrayList<>();
        if (isNullOrUndefined(raw)) return out;
        if (raw instanceof CharSequence) {
            String s = raw.toString().trim();
            if (s.startsWith("[")) {
                JSONArray arr = toJsonArray(s);
                for (int i = 0; i < arr.length(); i++) {
                    Object el = arr.opt(i);
                    if (!isNullOrUndefined(el)) out.add(String.valueOf(el));
                }
                return out;
            }
            for (String part : s.split(",")) {
                String p = part.trim();
                if (!p.isEmpty()) out.add(p);
            }
            return out;
        }
        JSONArray arr = toJsonArray(raw);
        for (int i = 0; i < arr.length(); i++) {
            Object el = arr.opt(i);
            if (!isNullOrUndefined(el)) out.add(String.valueOf(el));
        }
        return out;
    }

    /**
     * Converts a {@link JSONObject}, {@link JSONArray}, or primitive into a native Rhino JS value
     * when running inside a Rhino context; otherwise returns the original Java object.
     */
    public static Object toJs(Object value, Scriptable scopeHint) {
        if (value == null || value == JSONObject.NULL) return null;
        Context cx = Context.getCurrentContext();
        if (cx == null) return value;
        Scriptable scope = scopeHint;
        if (scope == null) {
            scope = cx.initStandardObjects();
        }
        return toJsInternal(cx, scope, value, 0);
    }

    private static Object toJsInternal(Context cx, Scriptable scope, Object val, int depth) {
        if (val == null || val == JSONObject.NULL || depth > MAX_DEPTH) return null;
        if (val instanceof String || val instanceof Boolean || val instanceof Number) {
            return val;
        }
        if (val instanceof JSONObject) {
            JSONObject obj = (JSONObject) val;
            Scriptable jsObj = cx.newObject(scope);
            Iterator<String> it = obj.keys();
            while (it.hasNext()) {
                String k = it.next();
                Object v = obj.opt(k);
                ScriptableObject.putProperty(jsObj, k, toJsInternal(cx, scope, v, depth + 1));
            }
            return jsObj;
        }
        if (val instanceof JSONArray) {
            JSONArray arr = (JSONArray) val;
            Scriptable jsArr = cx.newArray(scope, arr.length());
            for (int i = 0; i < arr.length(); i++) {
                ScriptableObject.putProperty(jsArr, i, toJsInternal(cx, scope, arr.opt(i), depth + 1));
            }
            return jsArr;
        }
        if (val instanceof Collection) {
            Collection<?> col = (Collection<?>) val;
            Scriptable jsArr = cx.newArray(scope, col.size());
            int idx = 0;
            for (Object el : col) {
                ScriptableObject.putProperty(jsArr, idx++, toJsInternal(cx, scope, el, depth + 1));
            }
            return jsArr;
        }
        if (val instanceof Map) {
            Scriptable jsObj = cx.newObject(scope);
            for (Map.Entry<?, ?> e : ((Map<?, ?>) val).entrySet()) {
                if (e.getKey() == null) continue;
                ScriptableObject.putProperty(jsObj, String.valueOf(e.getKey()),
                        toJsInternal(cx, scope, e.getValue(), depth + 1));
            }
            return jsObj;
        }
        return String.valueOf(val);
    }
}
