package com.lilinnan.shortcutx;

import com.lilinnan.shortcutx.data.ScriptStore;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;

/**
 * Privileged ContentProvider receiving:
 * <ul>
 *   <li>{@code run_script}: shortcut dispatch calls from {@code system_server} ({@link MainHook})</li>
 *   <li>{@code start_mcp} / {@code mcp_config} / {@code stop_mcp}: one-command CLI MCP startup
 *       returning ready-to-paste {@code mcpServers} JSON config for AI agents</li>
 * </ul>
 */
public class ScriptDispatchProvider extends ContentProvider {

    private static final String TAG = "ShortcutX-Provider";
    public static final String METHOD_RUN_SCRIPT = "run_script";
    public static final String METHOD_START_MCP = "start_mcp";
    public static final String METHOD_MCP_CONFIG = "mcp_config";
    public static final String METHOD_STOP_MCP = "stop_mcp";

    public static final String EXTRA_TRIGGER_ACTION = "trigger_action";
    public static final String EXTRA_SCREEN_LOCKED = "is_screen_locked";
    public static final String EXTRA_FOREGROUND_APP = "foreground_app";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Context ctx = getContext();
        if (ctx == null || method == null) return null;

        int callingUid = Binder.getCallingUid();
        boolean privileged = (callingUid == Process.SYSTEM_UID
                || callingUid == Process.ROOT_UID
                || callingUid == Process.SHELL_UID
                || callingUid == Process.myUid());

        if (METHOD_START_MCP.equals(method) || METHOD_MCP_CONFIG.equals(method) || METHOD_STOP_MCP.equals(method)) {
            if (!privileged) {
                throw new SecurityException("Unauthorized MCP control caller uid=" + callingUid);
            }
            return handleMcpControl(ctx, method, arg);
        }

        if (!METHOD_RUN_SCRIPT.equals(method)) return null;

        if (callingUid != Process.SYSTEM_UID && callingUid != Process.ROOT_UID && callingUid != Process.myUid()) {
            Log.w(TAG, "Rejected unauthorized run_script call from uid=" + callingUid);
            throw new SecurityException("Unauthorized caller uid=" + callingUid);
        }

        String triggerAction = extras != null ? extras.getString(EXTRA_TRIGGER_ACTION, "") : "";
        boolean isScreenLocked = extras != null && extras.getBoolean(EXTRA_SCREEN_LOCKED, false);
        String passedFg = extras != null ? extras.getString(EXTRA_FOREGROUND_APP, "") : "";
        String requestedId = arg == null ? "" : arg;

        ScriptStore.markHookActive(ctx);
        Log.i(TAG, "Dispatch -> ScriptRunnerService: trigger=" + triggerAction + ", fn=" + requestedId);

        Intent svc = new Intent(ctx, ScriptRunnerService.class);
        svc.putExtra(ScriptRunnerService.EXTRA_TRIGGER_ACTION, triggerAction);
        svc.putExtra(ScriptRunnerService.EXTRA_REQUESTED_ID, requestedId);
        svc.putExtra(ScriptRunnerService.EXTRA_SCREEN_LOCKED, isScreenLocked);
        svc.putExtra(ScriptRunnerService.EXTRA_FG_APP, passedFg);

        try {
            ctx.startForegroundService(svc);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start ScriptRunnerService: " + t.getMessage(), t);
        }

        Bundle result = new Bundle();
        result.putBoolean("ok", true);
        return result;
    }

    private Bundle handleMcpControl(Context ctx, String method, String arg) {
        Bundle out = new Bundle();
        if (METHOD_STOP_MCP.equals(method)) {
            McpServer.setEnabled(ctx, false);
            McpServerService.stop(ctx);
            McpServer.stop();
            out.putBoolean("ok", true);
            out.putBoolean("running", false);
            return out;
        }
        if (METHOD_START_MCP.equals(method)) {
            if ("reset_token".equalsIgnoreCase(arg == null ? "" : arg.trim())) {
                McpServer.regenerateToken(ctx);
            }
            McpServer.setEnabled(ctx, true);
            int port = McpServer.start(ctx);
            McpServerService.start(ctx);
            out.putBoolean("ok", port > 0);
        } else {
            out.putBoolean("ok", true);
        }
        out.putBoolean("running", McpServer.isRunning());
        out.putInt("port", McpServer.PORT);
        out.putString("url", McpServer.getEndpointUrl());
        out.putString("token", McpServer.getOrCreateToken(ctx));
        out.putString("adbForward", "adb forward tcp:" + McpServer.PORT + " tcp:" + McpServer.PORT);
        out.putString("mcpConfigJson", McpServer.buildClientConfigString(ctx, false));
        return out;
    }

    static boolean matchesForeground(String fgRaw, String ruleKey) {
        if (fgRaw.contains(ruleKey)) return true;
        int slash = ruleKey.indexOf('/');
        if (slash > 0 && slash + 1 < ruleKey.length() && ruleKey.charAt(slash + 1) == '.') {
            String pkg = ruleKey.substring(0, slash);
            String full = pkg + "/" + pkg + ruleKey.substring(slash + 1);
            if (fgRaw.contains(full)) return true;
        }
        return false;
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] sa, String so) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] sa) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] sa) { return 0; }
}
