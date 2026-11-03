package com.ykuee.backuptoolbox;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Set;

/** 设置页：备份格式、等级、目录、图标、恢复兼容、显示，以及重置环境。 */
public final class SettingsActivity extends Activity {

    private Prefs prefs;
    private BackupManager bm;

    private TextView valueFormat, valueLevel, valuePath;
    private CheckBox cbSelf, cbCustom, cbIcon, cbCompat, cbTime;
    private View rowPath;
    private Set<Integer> available;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.activity_settings);
        setTitle(R.string.settings_title);

        prefs = new Prefs(this);
        bm = new BackupManager(this);

        valueFormat = (TextView) findViewById(R.id.value_format);
        valueLevel = (TextView) findViewById(R.id.value_level);
        valuePath = (TextView) findViewById(R.id.value_custom_path);
        cbSelf = (CheckBox) findViewById(R.id.cb_self);
        cbCustom = (CheckBox) findViewById(R.id.cb_custom);
        cbIcon = (CheckBox) findViewById(R.id.cb_icon);
        cbCompat = (CheckBox) findViewById(R.id.cb_compat);
        cbTime = (CheckBox) findViewById(R.id.cb_time);
        rowPath = findViewById(R.id.row_custom_path);

        findViewById(R.id.row_format).setOnClickListener(v -> showFormatDialog());
        findViewById(R.id.row_level).setOnClickListener(v -> showLevelDialog());
        findViewById(R.id.row_custom_path).setOnClickListener(v -> showPathDialog());
        findViewById(R.id.row_reset).setOnClickListener(v -> confirmReset());
        findViewById(R.id.row_self).setOnClickListener(v -> cbSelf.toggle());
        findViewById(R.id.row_custom).setOnClickListener(v -> cbCustom.toggle());
        findViewById(R.id.row_icon).setOnClickListener(v -> cbIcon.toggle());
        findViewById(R.id.row_compat).setOnClickListener(v -> cbCompat.toggle());
        findViewById(R.id.row_time).setOnClickListener(v -> cbTime.toggle());

        cbSelf.setOnCheckedChangeListener((v, on) -> { prefs.setBackupSelf(on); refresh(); });
        cbCustom.setOnCheckedChangeListener((v, on) -> { prefs.setCustomDir(on); refresh(); });
        cbIcon.setOnCheckedChangeListener((v, on) -> { prefs.setBackupIcon(on); refresh(); });
        cbCompat.setOnCheckedChangeListener((v, on) -> { prefs.setCompat(on); refresh(); });
        cbTime.setOnCheckedChangeListener((v, on) -> { prefs.setShowTime(on); refresh(); });

        refresh();
        probeFormats();
    }

    private void refresh() {
        BackupManager.Fmt f = BackupManager.fmt(prefs.format());
        valueFormat.setText(usable(f) ? f.label : f.label + unavailableNote(f));
        valueLevel.setText(Integer.toString(prefs.level())
                + (f.maxLevel > 0 && prefs.level() > f.maxLevel
                ? "（" + f.ext + " 上限 " + f.maxLevel + "）" : ""));
        String path = prefs.customPath();
        valuePath.setText(path.isEmpty() ? "未设置" : path);
        rowPath.setAlpha(prefs.customDir() ? 1f : 0.45f);
        cbSelf.setChecked(prefs.backupSelf());
        cbCustom.setChecked(prefs.customDir());
        cbIcon.setChecked(prefs.backupIcon());
        cbCompat.setChecked(prefs.compat());
        cbTime.setChecked(prefs.showTime());
    }

    private boolean usable(BackupManager.Fmt f) {
        return available == null || available.contains(f.id);
    }

    private String unavailableNote(BackupManager.Fmt f) {
        return getString(R.string.format_unavailable, f.ext.replace(".tar.", ""));
    }

    /** 逐格式实测一次能否压缩出非空结果，缺二进制的（lz4/xz）会被排除。 */
    private void probeFormats() {
        thread(() -> {
            Set<Integer> got = null;
            try {
                bm.ensureTools();
                got = bm.availableFormats();
            } catch (Exception ignored) {
                // 无 root 或释放失败：不探测，格式列表按全部可选处理
            }
            final Set<Integer> a = got;
            runOnUiThread(() -> {
                available = a;
                refresh();
            });
        });
    }

    private void showFormatDialog() {
        BackupManager.Fmt[] fs = BackupManager.FMTS;
        CharSequence[] labels = new CharSequence[fs.length];
        int cur = 0;
        for (int i = 0; i < fs.length; i++) {
            labels[i] = usable(fs[i]) ? fs[i].label : fs[i].label + unavailableNote(fs[i]);
            if (fs[i].id == prefs.format()) cur = i;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.set_format)
                .setSingleChoiceItems(labels, cur, (d, which) -> {
                    if (!usable(fs[which])) {
                        Toast.makeText(this, R.string.format_unsupported_toast,
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    prefs.setFormat(fs[which].id);
                    refresh();
                    d.dismiss();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void showLevelDialog() {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setText(Integer.toString(prefs.level()));
        input.setSelectAllOnFocus(true);
        input.setHint("1-19");
        new AlertDialog.Builder(this)
                .setTitle(R.string.level_title)
                .setMessage("1 最快、19 最小。.tar 不压缩时该项无效；"
                        + ".tar.gz/.tar.xz/.tar.lz4 会被夹到 9。")
                .setView(input)
                .setPositiveButton("确定", (d, w) -> {
                    int v;
                    try {
                        v = Integer.parseInt(input.getText().toString().trim());
                    } catch (NumberFormatException e) {
                        Toast.makeText(this, "请输入 1 到 19 的数字", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    prefs.setLevel(v);
                    refresh();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showPathDialog() {
        if (!prefs.customDir()) {
            Toast.makeText(this, "请先打开「自定义备份目录」", Toast.LENGTH_SHORT).show();
            return;
        }
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setHint(R.string.path_hint);
        String cur = prefs.customPath();
        input.setText(cur);
        input.setSelectAllOnFocus(true);
        new AlertDialog.Builder(this)
                .setTitle(R.string.path_title)
                .setView(input)
                .setPositiveButton("确定", (d, w) -> {
                    String p = input.getText().toString().trim();
                    if (!p.startsWith("/")) {
                        Toast.makeText(this, R.string.path_need_absolute,
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    prefs.setCustomPath(p);
                    refresh();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmReset() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.set_reset)
                .setMessage(R.string.set_reset_hint)
                .setPositiveButton("重置", (d, w) -> {
                    prefs.reset();
                    bm.resetTools();
                    Toast.makeText(this, R.string.reset_done, Toast.LENGTH_LONG).show();
                    finish();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void thread(Runnable body) {
        Thread t = new Thread(body);
        t.setDaemon(true);
        t.start();
    }
}
