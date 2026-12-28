package com.lilinnan.shortcutx.data;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Known MIUI/HyperOS shortcut trigger actions with categories & display metadata.
 * Device verified: HyperOS 4.0 (OS4.0.100.1.XEOCNXM / Android 17 / API 37).
 */
public final class ShortcutTriggers {

    public static final String CUSTOM_PREFIX = "shortcutx_";
    public static final String OVERRIDE_KEY_PREFIX = "shortcutx_";

    public static final String CAT_ALL = "全部";
    public static final String CAT_KEY = "物理按键";
    public static final String CAT_AI = "AI 键";
    public static final String CAT_COMBO = "组合键";
    public static final String CAT_GESTURE = "手势";
    public static final String CAT_OTHER = "外设";

    public static final String[] CATEGORIES = {
            CAT_ALL, CAT_KEY, CAT_AI, CAT_COMBO, CAT_GESTURE, CAT_OTHER
    };

    private static final Map<String, String> LABELS;
    private static final Map<String, String> CATEGORY_MAP;

    static {
        Map<String, String> map = new LinkedHashMap<>();
        Map<String, String> cats = new LinkedHashMap<>();

        // 1. 单键规则 (singleKeyRules)
        add(map, cats, "double_click_power_key", "双击电源键", CAT_KEY);
        add(map, cats, "long_press_power_key", "长按电源键", CAT_KEY);
        add(map, cats, "five_click_power_key", "五击电源键", CAT_KEY);
        add(map, cats, "double_click_volume_down", "双击音量下键", CAT_KEY);
        add(map, cats, "long_press_home_key", "长按主页键", CAT_KEY);
        add(map, cats, "double_click_home", "双击主页键", CAT_KEY);
        add(map, cats, "long_press_back_key", "长按返回键", CAT_KEY);
        add(map, cats, "long_press_menu_key", "长按菜单键", CAT_KEY);
        add(map, cats, "long_press_camera_key", "长按相机键", CAT_KEY);
        add(map, cats, "long_press_shortcut_key", "长按快捷键 (gpio)", CAT_KEY);

        // 2. AI 键 (primaryKey: 690 / MiAiKeyRule & MiAiKeyRuleV2)
        add(map, cats, "double_click_mi_ai_key", "双击 AI 键", CAT_AI);
        add(map, cats, "long_press_mi_ai_key", "长按 AI 键", CAT_AI);
        add(map, cats, "click_mi_ai_key", "单击 AI 键", CAT_AI);

        // 3. 组合键规则 (combinationKeyRules)
        add(map, cats, "key_combination_power_volume_down", "电源键 + 音量下键", CAT_COMBO);
        add(map, cats, "key_combination_power_home", "电源键 + 主页键", CAT_COMBO);
        add(map, cats, "key_combination_power_back", "电源键 + 返回键", CAT_COMBO);
        add(map, cats, "key_combination_power_menu", "电源键 + 菜单键", CAT_COMBO);
        add(map, cats, "key_combination_volume_down_menu", "音量下键 + 菜单键", CAT_COMBO);
        add(map, cats, "key_combination_menu_back", "菜单键 + 返回键", CAT_COMBO);

        // 4. 手势规则 (gestureRules)
        add(map, cats, "back_double_tap", "轻敲背面两下", CAT_GESTURE);
        add(map, cats, "back_triple_tap", "轻敲背面三下", CAT_GESTURE);
        add(map, cats, "fingerprint_double_tap", "双击指纹键", CAT_GESTURE);
        add(map, cats, "three_gesture_down", "三指下滑", CAT_GESTURE);
        add(map, cats, "three_gesture_up", "三指上滑", CAT_GESTURE);
        add(map, cats, "three_gesture_long_press", "三指长按", CAT_GESTURE);
        add(map, cats, "two_gesture_long_press", "双指长按", CAT_GESTURE);
        add(map, cats, "double_knock", "指关节双击", CAT_GESTURE);
        add(map, cats, "knock_gesture_v", "指关节画 V", CAT_GESTURE);
        add(map, cats, "knock_slide_shape", "指关节区域截屏", CAT_GESTURE);
        add(map, cats, "knock_vertical_slid", "指关节竖滑", CAT_GESTURE);
        add(map, cats, "knock_long_press_horizontal_slid", "指关节长按横滑", CAT_GESTURE);

        // 5. 其他外设触发源
        add(map, cats, "camera_mr", "相机磁吸/物理快门", CAT_OTHER);
        add(map, cats, "keyboard", "外接键盘快捷键", CAT_OTHER);
        add(map, cats, "keyboard_fn", "外接键盘 Fn 快捷键", CAT_OTHER);
        add(map, cats, "proximity_sensor", "距离传感器触发", CAT_OTHER);
        add(map, cats, "stabilizer", "云台/稳定器触发", CAT_OTHER);

        LABELS = Collections.unmodifiableMap(map);
        CATEGORY_MAP = Collections.unmodifiableMap(cats);
    }

    private static void add(Map<String, String> labels, Map<String, String> cats,
                            String action, String label, String category) {
        labels.put(action, label);
        cats.put(action, category);
    }

    private ShortcutTriggers() {
    }

    public static Map<String, String> all() {
        return LABELS;
    }

    public static String getLabel(String action) {
        if (action == null) return "未知触发";
        String l = LABELS.get(action);
        return l != null ? l : action;
    }

    public static String getCategory(String action) {
        String c = CATEGORY_MAP.get(action);
        return c != null ? c : CAT_OTHER;
    }

    public static String getCategoryGlyph(String action) {
        String c = getCategory(action);
        if (CAT_AI.equals(c)) return "✦";
        if (CAT_KEY.equals(c)) return "⚡";
        if (CAT_COMBO.equals(c)) return "⌘";
        if (CAT_GESTURE.equals(c)) return "◎";
        return "◈";
    }

    public static String getDisplayName(String action) {
        if (action == null) return "unknown";
        String label = LABELS.get(action);
        return label != null ? label + " (" + action + ")" : action;
    }
}
