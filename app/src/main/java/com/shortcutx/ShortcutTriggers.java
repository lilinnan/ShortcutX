package com.shortcutx;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Known MIUI/HyperOS shortcut trigger actions extracted from:
 * - /system_ext/etc/input/miui_shortcut_config.json
 * - miui-services.jar (PowerKeyRule, MiAiKeyRule, MiAiKeyRuleV2, VolumeDownKeyRule,
 *   HomeKeyRule, CameraKeyRule, ShortcutKeyRule, MiuiGestureRuleManager, etc.)
 *
 * Device verified: HyperOS 4.0 (OS4.0.100.1.XEOCNXM / Android 17 / API 37).
 */
public final class ShortcutTriggers {

    /** Custom function prefix recognized when written directly to Settings.System. */
    public static final String CUSTOM_PREFIX = "shortcutx_";

    /** Override key prefix: Settings.System["shortcutx_" + action]. */
    public static final String OVERRIDE_KEY_PREFIX = "shortcutx_";

    private static final Map<String, String> LABELS;

    static {
        Map<String, String> map = new LinkedHashMap<>();

        // 1. 单键规则 (singleKeyRules)
        map.put("long_press_power_key", "长按电源键");
        map.put("double_click_power_key", "双击电源键");
        map.put("five_click_power_key", "五击电源键");
        map.put("long_press_home_key", "长按主页键");
        map.put("long_press_back_key", "长按返回键");
        map.put("long_press_menu_key", "长按菜单键");
        map.put("double_click_home", "双击主页键");
        map.put("double_click_volume_down", "双击音量下键");
        map.put("long_press_camera_key", "长按相机键");
        map.put("long_press_shortcut_key", "长按快捷键(gpio-keys)");

        // 2. AI 键 (primaryKey: 690 / MiAiKeyRule & MiAiKeyRuleV2)
        map.put("click_mi_ai_key", "单击 AI 键");
        map.put("double_click_mi_ai_key", "双击 AI 键");
        map.put("long_press_mi_ai_key", "长按 AI 键");

        // 3. 组合键规则 (combinationKeyRules)
        map.put("key_combination_power_back", "电源键 + 返回键");
        map.put("key_combination_power_home", "电源键 + 主页键");
        map.put("key_combination_power_menu", "电源键 + 菜单键");
        map.put("key_combination_power_volume_down", "电源键 + 音量下键");
        map.put("key_combination_volume_down_menu", "音量下键 + 菜单键");
        map.put("key_combination_menu_back", "菜单键 + 返回键");

        // 4. 手势规则 (gestureRules)
        map.put("back_double_tap", "轻敲背面两下");
        map.put("back_triple_tap", "轻敲背面三下");
        map.put("fingerprint_double_tap", "双击指纹键");
        map.put("three_gesture_down", "三指下滑");
        map.put("three_gesture_up", "三指上滑");
        map.put("three_gesture_long_press", "三指长按");
        map.put("two_gesture_long_press", "双指长按");
        map.put("double_knock", "指关节双击");
        map.put("knock_gesture_v", "指关节画 V");
        map.put("knock_slide_shape", "指关节区域截屏");
        map.put("knock_vertical_slid", "指关节竖滑");
        map.put("knock_long_press_horizontal_slid", "指关节长按横滑");

        // 5. 其他 ShortCutActionsUtils 中出现的触发源 (action)
        map.put("camera_mr", "相机磁吸/物理快门");
        map.put("keyboard", "外接键盘快捷键");
        map.put("keyboard_fn", "外接键盘 Fn 快捷键");
        map.put("proximity_sensor", "距离传感器触发");
        map.put("stabilizer", "云台/稳定器触发");

        LABELS = Collections.unmodifiableMap(map);
    }

    private ShortcutTriggers() {
    }

    public static Map<String, String> all() {
        return LABELS;
    }

    public static String getDisplayName(String action) {
        if (action == null) {
            return "unknown";
        }
        String label = LABELS.get(action);
        return label != null ? label + " (" + action + ")" : action;
    }
}
