package com.shortcutx;

import com.shortcutx.data.ScriptItem;
import com.shortcutx.data.ScriptStore;
import com.shortcutx.ui.GlassDialog;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Share-sheet target: appears in the system share panel ("用 ShortcutX 脚本处理").
 * Receives ACTION_SEND / ACTION_SEND_MULTIPLE content (text, images, files), lets the user
 * pick one of their scripts, then runs it through {@link ScriptRunnerService}.
 *
 * <p>The script receives the shared content through its entry context:</p>
 * <ul>
 *   <li>{@code ctx.triggerAction} = {@code "share"}</li>
 *   <li>{@code ctx.sharedText} — shared text (may be empty)</li>
 *   <li>{@code ctx.sharedMime} — shared MIME type</li>
 *   <li>{@code ctx.sharedFiles} — array of local file paths (shared URIs copied to app cache)</li>
 * </ul>
 */
public class ShareTargetActivity extends Activity {

    public static final String EXTRA_DIRECT_SCRIPT_ID = "direct_script_id";

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        if (intent == null) {
            finish();
            return;
        }
        String action = intent.getAction();
        if (!Intent.ACTION_SEND.equals(action) && !Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            finish();
            return;
        }

        final String mime = intent.getType() == null ? "" : intent.getType();
        String text = "";
        CharSequence cs = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (cs != null) text = cs.toString();
        final ArrayList<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(action)) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) uris.add(u);
        } else {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) uris.addAll(list);
        }
        // Some apps deliver content only through ClipData.
        ClipData clip = intent.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                ClipData.Item item = clip.getItemAt(i);
                if (item.getUri() != null && !uris.contains(item.getUri())) {
                    uris.add(item.getUri());
                } else if (item.getText() != null && TextUtils.isEmpty(text)) {
                    text = item.getText().toString();
                }
            }
        }
        final String sharedText = text;
        String directId = intent.getStringExtra(EXTRA_DIRECT_SCRIPT_ID);
        if (TextUtils.isEmpty(directId) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            String scId = intent.getStringExtra(Intent.EXTRA_SHORTCUT_ID);
            if (scId != null && scId.startsWith("share_")) {
                directId = scId.substring(6);
            }
        }
        final String targetScriptId = directId;

        final Dialog loading = GlassDialog.showLoading(this, "正在读取分享内容...");

        EXECUTOR.execute(() -> {
            final ArrayList<String> copied = new ArrayList<>();
            final File dir = new File(getCacheDir(), "share_in");
            try {
                if (dir.exists()) {
                    File[] old = dir.listFiles();
                    if (old != null) {
                        for (File f : old) {
                            //noinspection ResultOfMethodCallIgnored
                            f.delete();
                        }
                    }
                }
                if (!dir.exists()) dir.mkdirs();
                long now = System.currentTimeMillis();
                for (int i = 0; i < uris.size(); i++) {
                    Uri uri = uris.get(i);
                    String ext = extensionFor(mime, uri);
                    File out = new File(dir, "share_" + now + "_" + i + ext);
                    try (InputStream in = getContentResolver().openInputStream(uri);
                         OutputStream os = new FileOutputStream(out)) {
                        if (in == null) continue;
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                        copied.add(out.getAbsolutePath());
                    } catch (Throwable t) {
                        ScriptStore.appendLog(this, "读取分享文件失败: " + t.getMessage());
                    }
                }
            } catch (Throwable t) {
                ScriptStore.appendLog(this, "准备分享目录失败: " + t.getMessage());
            }
            runOnUiThread(() -> {
                try {
                    loading.dismiss();
                } catch (Throwable ignored) {
                }
                if (isFinishing() || isDestroyed()) return;
                ScriptStore.appendLog(this, "收到分享内容: 文本=" + sharedText.length()
                        + " 字符, 文件=" + copied.size() + ", mime=" + mime
                        + (TextUtils.isEmpty(targetScriptId) ? "" : ", direct=" + targetScriptId));
                if (!TextUtils.isEmpty(targetScriptId)) {
                    ScriptItem direct = ScriptStore.findById(this, targetScriptId);
                    if (direct != null) {
                        launchScript(direct, sharedText, copied, mime);
                        return;
                    }
                    Toast.makeText(this, "目标脚本不存在，请手动选择", Toast.LENGTH_SHORT).show();
                }
                showScriptChooser(sharedText, copied, mime);
            });
        });
    }

    private void showScriptChooser(final String sharedText, final ArrayList<String> files, final String mime) {
        final List<ScriptItem> all = ScriptStore.getAll(this);
        final java.util.Set<String> enabledIds = ScriptStore.getShareEnabledIds(this);
        final List<ScriptItem> scripts = new ArrayList<>();
        if (!enabledIds.isEmpty()) {
            for (ScriptItem s : all) {
                if (enabledIds.contains(s.id)) scripts.add(s);
            }
        }
        if (scripts.isEmpty()) {
            scripts.addAll(all);
        }
        if (scripts.size() == 1) {
            launchScript(scripts.get(0), sharedText, files, mime);
            return;
        }
        if (scripts.isEmpty()) {
            GlassDialog.showConfirm(this, "暂无可用脚本", "请先在 ShortcutX 中创建脚本。", "去创建", false,
                    () -> {
                        startActivity(new Intent(this, MainActivity.class));
                        finish();
                    },
                    this::finish);
            return;
        }
        String[] names = new String[scripts.size()];
        for (int i = 0; i < scripts.size(); i++) {
            names[i] = scripts.get(i).name;
        }
        GlassDialog.showMenu(this, "选择脚本", names,
                which -> launchScript(scripts.get(which), sharedText, files, mime),
                this::finish);
    }

    private void launchScript(ScriptItem script, String sharedText, ArrayList<String> files, String mime) {
        try {
            Intent svc = new Intent(this, ScriptRunnerService.class);
            svc.putExtra(ScriptRunnerService.EXTRA_TRIGGER_ACTION, "share");
            svc.putExtra(ScriptRunnerService.EXTRA_REQUESTED_ID, script.id);
            svc.putExtra(ScriptRunnerService.EXTRA_SCREEN_LOCKED, false);
            svc.putExtra(ScriptRunnerService.EXTRA_FG_APP, "");
            svc.putExtra(ScriptRunnerService.EXTRA_SHARED_TEXT, sharedText == null ? "" : sharedText);
            svc.putExtra(ScriptRunnerService.EXTRA_SHARED_MIME, mime == null ? "" : mime);
            svc.putStringArrayListExtra(ScriptRunnerService.EXTRA_SHARED_FILES,
                    files == null ? new ArrayList<String>() : files);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }
            Toast.makeText(this, "正在运行: " + script.name, Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(this, "启动脚本失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
            ScriptStore.appendLog(this, "分享启动脚本失败: " + t.getMessage());
        }
        finish();
    }

    private static String extensionFor(String mime, Uri uri) {
        String m = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
        if (m.equals("image/png")) return ".png";
        if (m.equals("image/jpeg") || m.equals("image/jpg")) return ".jpg";
        if (m.equals("image/webp")) return ".webp";
        if (m.equals("image/gif")) return ".gif";
        if (m.equals("image/heic") || m.equals("image/heif")) return ".heic";
        if (m.equals("text/plain")) return ".txt";
        if (m.equals("application/pdf")) return ".pdf";
        if (m.equals("video/mp4")) return ".mp4";
        if (m.equals("audio/mpeg")) return ".mp3";
        String last = uri == null || uri.getLastPathSegment() == null ? "" : uri.getLastPathSegment();
        int dot = last.lastIndexOf('.');
        if (dot >= 0 && dot < last.length() - 1 && last.length() - dot <= 8) {
            return last.substring(dot);
        }
        return ".bin";
    }
}
