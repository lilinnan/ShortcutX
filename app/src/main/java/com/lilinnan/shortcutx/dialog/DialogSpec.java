package com.lilinnan.shortcutx.dialog;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Clean, orthogonal specification models parsed from JS/JSON for the ShortcutX dialog engine:
 * <ul>
 *   <li>{@link WindowSpec} — window geometry, backdrop, dismissal policy, animation, theme</li>
 *   <li>{@link PageSpec} — single page within a dialog's navigation stack (header + body + footer)</li>
 *   <li>{@link HeaderSpec} — optional title, subtitle, back button, and right-side header actions</li>
 *   <li>{@link FooterSpec} — sticky footer bar with arbitrary custom buttons &amp; layout</li>
 *   <li>{@link ButtonSpec} — unified button model used in footers, headers, and inline buttons</li>
 * </ul>
 */
public final class DialogSpec {

    private DialogSpec() {
    }

    public static final class WindowSpec {
        public String position = "center";   // center | bottom | top | fullscreen
        public double widthRatio = 0;        // 0 = auto, (0..1] = screen fraction
        public int widthDp = 0;              // >0 = fixed dp width
        public double maxHeightRatio = 0.78; // screen height fraction for scrollable body
        public float dim = 0.62f;            // backdrop dark scrim alpha 0..1
        public boolean cancelOnTouchOutside = true;
        public boolean cancelOnBack = true;
        public boolean interceptClose = false;
        public String theme = "auto";        // auto | light | dark
        public int radius = 22;              // card corner radius dp
        public String bgColor = "";          // optional custom surface color
        public String animation = "";        // auto | scale | slide_up | slide_down | fade | none
        public boolean closeOnAction = false;// true for one-shot api.ui.show() convenience
        public boolean excludeFromScreenshot = false; // auto-hide transparently during api.screenshot()
        public boolean secure = false;       // Android FLAG_SECURE (prevent system screen record / recents preview)
        public PageSpec initialPage;

        public static WindowSpec fromJson(JSONObject raw) {
            WindowSpec w = new WindowSpec();
            if (raw == null) {
                w.initialPage = new PageSpec();
                return w;
            }
            w.position = raw.optString("position", "center").trim().toLowerCase(Locale.ROOT);
            if ("sheet".equals(w.position)) w.position = "bottom";
            if ("full".equals(w.position)) w.position = "fullscreen";

            Object widthObj = raw.opt("width");
            if (widthObj instanceof Number) {
                double val = ((Number) widthObj).doubleValue();
                if (val > 0 && val <= 1.0) w.widthRatio = val;
                else if (val > 1.0) w.widthDp = (int) Math.round(val);
            } else if (widthObj instanceof String) {
                String ws = ((String) widthObj).trim().toLowerCase(Locale.ROOT);
                if ("full".equals(ws) || "match".equals(ws)) w.widthRatio = 1.0;
            }

            if (raw.has("maxHeight")) {
                double mh = raw.optDouble("maxHeight", 0.78);
                if (!Double.isNaN(mh) && mh > 0.15 && mh <= 1.0) w.maxHeightRatio = mh;
            }
            if (raw.has("dim")) {
                double d = raw.optDouble("dim", 0.62);
                if (!Double.isNaN(d)) w.dim = (float) Math.max(0.0, Math.min(1.0, d));
            }
            if (raw.has("cancelOnTouchOutside")) {
                w.cancelOnTouchOutside = raw.optBoolean("cancelOnTouchOutside", true);
            } else if (raw.has("cancelable")) {
                w.cancelOnTouchOutside = raw.optBoolean("cancelable", true);
            }
            if (raw.has("cancelOnBack")) {
                w.cancelOnBack = raw.optBoolean("cancelOnBack", true);
            } else if (raw.has("cancelable")) {
                w.cancelOnBack = raw.optBoolean("cancelable", true);
            }
            w.interceptClose = raw.optBoolean("interceptClose", false);
            w.theme = raw.optString("theme", "auto").trim().toLowerCase(Locale.ROOT);
            if (raw.has("radius")) {
                w.radius = Math.max(0, raw.optInt("radius", 22));
            }
            w.bgColor = raw.optString("bgColor", raw.optString("bg", ""));
            w.animation = raw.optString("animation", "").trim().toLowerCase(Locale.ROOT);
            w.closeOnAction = raw.optBoolean("closeOnAction", false);
            w.excludeFromScreenshot = raw.optBoolean("excludeFromScreenshot",
                    raw.optBoolean("hideInScreenshot", raw.optBoolean("skipScreenshot", false)));
            w.secure = raw.optBoolean("secure", false);

            // Allow passing either { position, page: { title, body, footer } }
            // OR flat shorthand { position, title, body, footer } directly!
            JSONObject pageObj = raw.optJSONObject("page");
            w.initialPage = PageSpec.fromJson(pageObj != null ? pageObj : raw);
            return w;
        }
    }

    public static final class PageSpec {
        public String id = "";
        public String title = "";
        public String subtitle = "";
        public boolean showBreadcrumb = false;
        public HeaderSpec header = new HeaderSpec();
        public List<JSONObject> body = new ArrayList<>();
        public FooterSpec footer; // null = no footer
        public boolean paddedBody = true;
        public Boolean preserveScroll = null; // null = auto (keep when same pageId on render)

        public static PageSpec fromJson(JSONObject raw) {
            PageSpec p = new PageSpec();
            if (raw == null) return p;
            p.id = raw.optString("id", "");
            p.title = raw.optString("title", "");
            p.subtitle = raw.optString("subtitle", "");
            p.showBreadcrumb = raw.optBoolean("showBreadcrumb", false);
            p.paddedBody = !raw.has("padded") || raw.optBoolean("padded", true);
            if (raw.has("preserveScroll")) {
                p.preserveScroll = raw.optBoolean("preserveScroll", true);
            }

            JSONObject hdr = raw.optJSONObject("header");
            if (hdr != null) {
                p.header = HeaderSpec.fromJson(hdr);
                if (!p.header.title.isEmpty() && p.title.isEmpty()) p.title = p.header.title;
                if (!p.header.subtitle.isEmpty() && p.subtitle.isEmpty()) p.subtitle = p.header.subtitle;
            } else {
                p.header = new HeaderSpec();
                if (raw.has("hideHeader")) p.header.hidden = raw.optBoolean("hideHeader", false);
            }
            // Auto-hide header if explicitly hidden or completely empty at root without actions
            if (hdr == null && p.title.isEmpty() && p.subtitle.isEmpty()
                    && p.header.actions.isEmpty() && !"true".equals(p.header.showBack)) {
                p.header.autoHideWhenRoot = true;
            }

            Object bodyRaw = raw.opt("body");
            if (bodyRaw == null) bodyRaw = raw.opt("children");
            if (bodyRaw == null) bodyRaw = raw.opt("items");
            if (bodyRaw instanceof JSONArray) {
                JSONArray arr = (JSONArray) bodyRaw;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject node = normalizeNode(arr.opt(i));
                    if (node != null) p.body.add(node);
                }
            } else if (bodyRaw instanceof JSONObject) {
                p.body.add((JSONObject) bodyRaw);
            } else if (bodyRaw instanceof String && !((String) bodyRaw).isEmpty()) {
                try {
                    p.body.add(new JSONObject().put("type", "text").put("text", bodyRaw));
                } catch (Throwable ignored) {
                }
            }

            // Support shorthand `message` when body is empty
            if (p.body.isEmpty() && raw.has("message")) {
                String msg = raw.optString("message", "");
                if (!msg.isEmpty()) {
                    try {
                        p.body.add(new JSONObject().put("type", "text").put("text", msg));
                    } catch (Throwable ignored) {
                    }
                }
            }

            // Footer: accepts { layout, buttons } OR direct button array [...] OR `buttons: [...]`
            Object footerRaw = raw.opt("footer");
            if (footerRaw == null && raw.has("buttons")) footerRaw = raw.opt("buttons");
            if (footerRaw instanceof JSONArray) {
                p.footer = FooterSpec.fromButtonArray((JSONArray) footerRaw);
            } else if (footerRaw instanceof JSONObject) {
                p.footer = FooterSpec.fromJson((JSONObject) footerRaw);
            }
            return p;
        }

        public static JSONObject normalizeNode(Object raw) {
            if (raw instanceof JSONObject) return (JSONObject) raw;
            if (raw instanceof String) {
                try {
                    return new JSONObject().put("type", "item").put("title", raw).put("value", raw);
                } catch (Throwable ignored) {
                }
            }
            return null;
        }
    }

    public static final class HeaderSpec {
        public boolean hidden = false;
        public boolean autoHideWhenRoot = false;
        public String title = "";
        public String subtitle = "";
        public String align = "start";       // start | center
        public String showBack = "auto";     // auto | true | false
        public boolean divider = true;
        public List<ButtonSpec> actions = new ArrayList<>();

        public static HeaderSpec fromJson(JSONObject raw) {
            HeaderSpec h = new HeaderSpec();
            if (raw == null) return h;
            h.hidden = raw.optBoolean("hidden", false);
            h.title = raw.optString("title", "");
            h.subtitle = raw.optString("subtitle", "");
            h.align = raw.optString("align", "start").trim().toLowerCase(Locale.ROOT);
            Object sb = raw.opt("showBack");
            if (sb instanceof Boolean) h.showBack = ((Boolean) sb) ? "true" : "false";
            else if (sb != null) h.showBack = String.valueOf(sb).trim().toLowerCase(Locale.ROOT);
            h.divider = !raw.has("divider") || raw.optBoolean("divider", true);
            JSONArray acts = raw.optJSONArray("actions");
            if (acts != null) {
                for (int i = 0; i < acts.length(); i++) {
                    ButtonSpec b = ButtonSpec.fromJson(acts.opt(i));
                    if (b != null) h.actions.add(b);
                }
            }
            return h;
        }
    }

    public static final class FooterSpec {
        public String layout = "row";        // row | column | end
        public boolean divider = false;
        public List<ButtonSpec> buttons = new ArrayList<>();

        public static FooterSpec fromJson(JSONObject raw) {
            FooterSpec f = new FooterSpec();
            if (raw == null) return f;
            f.layout = raw.optString("layout", "row").trim().toLowerCase(Locale.ROOT);
            f.divider = raw.optBoolean("divider", false);
            JSONArray arr = raw.optJSONArray("buttons");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    ButtonSpec b = ButtonSpec.fromJson(arr.opt(i));
                    if (b != null) f.buttons.add(b);
                }
            }
            return f.buttons.isEmpty() ? null : f;
        }

        public static FooterSpec fromButtonArray(JSONArray arr) {
            if (arr == null || arr.length() == 0) return null;
            FooterSpec f = new FooterSpec();
            for (int i = 0; i < arr.length(); i++) {
                ButtonSpec b = ButtonSpec.fromJson(arr.opt(i));
                if (b != null) f.buttons.add(b);
            }
            return f.buttons.isEmpty() ? null : f;
        }
    }

    public static final class ButtonSpec {
        public String id = "";
        public String text = "";
        public String icon = "";             // optional built-in icon: close | back | plus
        public String variant = "secondary"; // primary | secondary | danger | outline | ghost
        public String bg = "";
        public String color = "";
        public String borderColor = "";
        public Boolean bold = null;
        public int radius = 999;
        public float weight = 1f;
        public String action = "event";      // event | submit | back | close
        public String value = "";
        public boolean close = false;
        public boolean disabled = false;
        public String disabledReason = "";
        public boolean visible = true;

        public static ButtonSpec fromJson(Object raw) {
            if (raw == null || raw == JSONObject.NULL) return null;
            if (raw instanceof String) {
                ButtonSpec b = new ButtonSpec();
                b.text = (String) raw;
                b.id = b.text;
                b.value = b.text;
                return b;
            }
            if (!(raw instanceof JSONObject)) return null;
            JSONObject o = (JSONObject) raw;
            ButtonSpec b = new ButtonSpec();
            b.id = DialogStyle.firstNonEmpty(o.optString("id", ""), o.optString("key", ""));
            b.text = DialogStyle.firstNonEmpty(o.optString("text", ""), o.optString("title", ""), o.optString("label", ""));
            b.icon = o.optString("icon", "");
            b.variant = o.optString("variant", o.optBoolean("primary", false) ? "primary"
                    : (o.optBoolean("danger", false) ? "danger" : "secondary"));
            b.bg = DialogStyle.firstNonEmpty(o.optString("bg", ""), o.optString("bgColor", ""));
            b.color = DialogStyle.firstNonEmpty(o.optString("color", ""), o.optString("textColor", ""));
            b.borderColor = o.optString("borderColor", "");
            if (o.has("bold")) b.bold = o.optBoolean("bold", false);
            b.radius = o.optInt("radius", 999);
            double w = o.optDouble("weight", 1.0);
            b.weight = (!Double.isNaN(w) && w > 0) ? (float) w : 1f;
            b.action = o.optString("action", "event").trim().toLowerCase(Locale.ROOT);
            b.value = o.optString("value", "");
            b.close = o.optBoolean("close", false);
            b.disabled = o.optBoolean("disabled", false);
            b.disabledReason = o.optString("disabledReason", "");
            b.visible = !o.has("visible") || o.optBoolean("visible", true);
            if (b.id.isEmpty()) b.id = !b.value.isEmpty() ? b.value : (!b.text.isEmpty() ? b.text : b.action);
            return b;
        }
    }
}
