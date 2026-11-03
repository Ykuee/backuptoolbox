package com.ykuee.backuptoolbox;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class MainActivity extends Activity {

    private static final int RADIO_BASE = 100;

    private AppAdapter adapter;
    private BackupManager bm;
    private Prefs prefs;
    private TextView status;
    private EditText search;
    private CheckBox showSystem;
    private Button btnBackup, btnRestore, btnRefresh, btnSelectAll, btnSort;
    private ProgressBar progBar;

    // 进度：脚本报 SIZE/PROG/END/MARK 四类行，字节累加放在 Java（设备 shell 只有 32 位算术）
    private final List<String> jobTags = new ArrayList<>();
    private final List<Long> jobSizes = new ArrayList<>();
    private String jobHead = "", jobPhase = "", jobVerb = "已处理";
    private int jobIndex, jobCount, jobApps;
    private long jobDone, jobTotal, jobBytes;
    private long jobUiMs, jobNotifMs, jobStartMs, refT, refD;

    private final List<AppEntry> all = new ArrayList<>();
    private final StringBuilder log = new StringBuilder();
    private volatile boolean busy;
    private volatile boolean rootProbing;
    private boolean rooted;
    private String statusBase = "";
    /** 列表刷新会顶掉状态行，恢复完成的文案借这个字段在刷新后再落地。 */
    private String pendingStatus;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.activity_main);

        status = (TextView) findViewById(R.id.status);
        progBar = (ProgressBar) findViewById(R.id.progress);
        search = (EditText) findViewById(R.id.search);
        showSystem = (CheckBox) findViewById(R.id.show_system);
        btnBackup = (Button) findViewById(R.id.btn_backup);
        btnRestore = (Button) findViewById(R.id.btn_restore);
        btnRefresh = (Button) findViewById(R.id.btn_refresh);
        btnSelectAll = (Button) findViewById(R.id.btn_select_all);
        btnSort = (Button) findViewById(R.id.btn_sort);
        ListView list = (ListView) findViewById(R.id.list);

        prefs = new Prefs(this);
        adapter = new AppAdapter(this);
        adapter.setOnChanged(this::updateSelectionBar);
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, pos, id) -> adapter.toggle(adapter.getItem(pos).pkg));

        bm = new BackupManager(this);

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { applyFilter(); }
            @Override public void afterTextChanged(Editable s) {}
        });
        showSystem.setOnCheckedChangeListener((v, on) -> reload());

        btnBackup.setOnClickListener(v -> startBackup());
        btnRestore.setOnClickListener(v -> startRestore());
        btnRefresh.setOnClickListener(v -> reload());
        btnSelectAll.setOnClickListener(v -> adapter.checkAllShown(!adapter.allShownChecked()));
        btnSort.setOnClickListener(v -> showSortDialog());

        updateSortButton();
        askNotificationPermission();
        checkRootThenLoad();
    }

    /** 前台服务的进度通知需要这个权限；不给也能跑，只是看不见进度。 */
    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return;
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) return;
        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 界面可能被回收过，回来先和后台任务对齐，别让人在任务跑着的时候再点一次
        if (BackupService.isRunning()) {
            if (!busy) setBusy(true, "任务进行中，详情见菜单「查看日志」…");
        } else if (busy) {
            setBusy(false, statusBase);
        }
        // 设置页可能改了格式、目录、显示与排序，回来一律按新偏好重刷
        if (rooted && !bm.toolsReady()) {
            thread(() -> {
                try {
                    bm.ensureTools();
                    appendLog("[root] 压缩工具已重新释放");
                } catch (Exception e) {
                    appendLog("[err] 工具重新释放失败: " + e);
                }
            });
        }
        updateSortButton();
        applyFilter();
        if (rooted) refreshBackupMarks();
        showStatus(statusBase);
    }

    @Override
    protected void onDestroy() {
        busy = false;
        super.onDestroy();
    }

    // ---------- 初始化 ----------

    /**
     * 列表先用公开 API 出来，root 在后台探测：
     * 新装的应用第一次调用 su 会弹授权框，用户慢慢点也不会把列表卡住。
     */
    private void checkRootThenLoad() {
        loadApps();
        if (rooted || rootProbing) return;
        rootProbing = true;
        showStatus(statusBase);
        thread(() -> {
            boolean ok = false;
            boolean denied = false;
            try {
                Root.Result r = Root.run("id -u\n", null, 30);
                appendLog("[root] code=" + r.code + " uid=[" + r.out.trim() + "] err=[" + r.err.trim() + "]");
                if (r.ok() && "0".equals(r.out.trim())) {
                    bm.ensureTools();
                    ok = true;
                    appendLog("[root] 挂载命名空间：" + (Root.usingGlobalNamespace()
                            ? "已切到全局，/data/data 可读"
                            : "仍是应用私有，内部数据可能备份不到"));
                }
            } catch (Exception e) {
                denied = String.valueOf(e.getMessage()).contains("error=13");
                appendLog("[err] root 工具准备失败: " + e);
            }
            final boolean root = ok;
            final int hint = denied ? R.string.root_exec_denied : R.string.no_root;
            runOnUiThread(() -> {
                rootProbing = false;
                rooted = root;
                appendLog("[root] " + (root ? "已授权，工具已释放" : "未授权或超时"));
                if (!root) {
                    appendLog("[warn] 未取得 root");
                    toast(getString(hint));
                }
                showStatus(statusBase);
                if (root) refreshBackupMarks();
            });
        });
    }

    private void refreshBackupMarks() {
        thread(() -> {
            final Map<String, BackupManager.Summary> backed = bm.backupSummaries();
            runOnUiThread(() -> {
                adapter.markBackups(backed);
                applyFilter();
            });
        });
    }

    private void loadApps() {
        final boolean withSystem = showSystem.isChecked();
        setBusy(true, getString(R.string.loading));
        thread(() -> {
            final List<AppEntry> next;
            try {
                next = AppEntry.load(getPackageManager(), withSystem);
            } catch (Exception e) {
                appendLog("[err] 列表读取失败: " + e);
                runOnUiThread(() -> {
                    setBusy(false, "列表读取失败：" + e);
                    toast("列表读取失败");
                });
                return;
            }
            final Map<String, BackupManager.Summary> backed = rooted ? bm.backupSummaries() : null;
            appendLog("[list] " + next.size() + " 项，含系统应用=" + withSystem);
            runOnUiThread(() -> {
                all.clear();
                all.addAll(next);
                applyFilter();
                if (backed != null) adapter.markBackups(backed);
                if (next.size() <= 2) {
                    setBusy(false, getString(R.string.app_list_blocked));
                    toast(getString(R.string.app_list_blocked));
                } else {
                    String done = pendingStatus;
                    pendingStatus = null;
                    setBusy(false, done != null ? done : next.size() + " 个应用");
                }
            });
        });
    }

    private void applyFilter() {
        String q = search.getText().toString().trim().toLowerCase(Locale.ROOT);
        List<AppEntry> shown = new ArrayList<>();
        for (AppEntry e : all) {
            if (q.isEmpty()
                    || e.label.toLowerCase(Locale.ROOT).contains(q)
                    || e.pkg.toLowerCase(Locale.ROOT).contains(q)) {
                shown.add(e);
            }
        }
        sortShown(shown);
        adapter.setItems(shown);
    }

    // ---------- 排序 ----------

    private void sortShown(List<AppEntry> shown) {
        final int key = prefs.sortKey();
        final boolean desc = prefs.sortDesc();
        final Collator col = Collator.getInstance(Locale.CHINA);
        Comparator<AppEntry> c = (a, b) -> {
            int r;
            switch (key) {
                case Prefs.SORT_INSTALLED:
                    r = Long.compare(a.firstInstall, b.firstInstall);
                    break;
                case Prefs.SORT_UPDATED:
                    r = Long.compare(a.lastUpdate, b.lastUpdate);
                    break;
                case Prefs.SORT_BACKUP:
                    r = Long.compare(backupTime(a), backupTime(b));
                    break;
                default:
                    r = col.compare(a.label, b.label);
            }
            if (r == 0) r = col.compare(a.label, b.label);
            if (r == 0) r = a.pkg.compareTo(b.pkg);
            return desc ? -r : r;
        };
        Collections.sort(shown, c);
        if (!prefs.pinDiff()) return;
        // 版本不同的顶到前面，组内仍保持上面的次序
        List<AppEntry> top = new ArrayList<>();
        List<AppEntry> rest = new ArrayList<>();
        for (AppEntry e : shown) {
            (adapter.versionDiffers(e) ? top : rest).add(e);
        }
        shown.clear();
        shown.addAll(top);
        shown.addAll(rest);
    }

    private long backupTime(AppEntry e) {
        BackupManager.Summary s = adapter.summaryOf(e.pkg);
        return s == null ? 0 : s.time;
    }

    private void updateSortButton() {
        String label = getString(R.string.sort_button) + "："
                + Prefs.SORT_LABELS[prefs.sortKey()]
                + (prefs.sortDesc() ? " ↓" : " ↑");
        if (prefs.pinDiff()) label += " ·" + getString(R.string.pin_diff_on);
        btnSort.setText(label);
    }

    private void showSortDialog() {
        final int cur = prefs.sortKey();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, 0);

        RadioGroup group = new RadioGroup(this);
        for (int i = 0; i < Prefs.SORT_LABELS.length; i++) {
            RadioButton rb = new RadioButton(this);
            rb.setId(RADIO_BASE + i);
            rb.setText(Prefs.SORT_LABELS[i]);
            rb.setChecked(i == cur);
            group.addView(rb);
        }
        box.addView(group);

        final CheckBox desc = new CheckBox(this);
        desc.setText(getString(R.string.sort_desc) + "（时间类从新到旧 / 名称从 Z 到 A）");
        desc.setChecked(prefs.sortDesc());
        box.addView(desc);

        final CheckBox pin = new CheckBox(this);
        pin.setText(R.string.sort_pin_diff);
        pin.setChecked(prefs.pinDiff());
        box.addView(pin);

        new AlertDialog.Builder(this)
                .setTitle(R.string.sort_title)
                .setView(box)
                .setPositiveButton("确定", (d, w) -> {
                    int id = group.getCheckedRadioButtonId();
                    prefs.setSortKey(id >= RADIO_BASE
                            ? id - RADIO_BASE : prefs.sortKey());
                    prefs.setSortDesc(desc.isChecked());
                    prefs.setPinDiff(pin.isChecked());
                    updateSortButton();
                    applyFilter();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void updateSelectionBar() {
        btnSelectAll.setText(adapter.allShownChecked()
                ? R.string.unselect_all : R.string.select_all);
        showStatus(statusBase);
    }

    // ---------- 备份 ----------

    private void startBackup() {
        if (busy) return;
        if (!rooted) {
            toast(getString(R.string.no_root));
            return;
        }
        Set<String> picked = adapter.checkedPackages();
        if (picked.isEmpty()) {
            toast(getString(R.string.nothing_checked));
            return;
        }
        final List<AppEntry> todo = new ArrayList<>();
        for (AppEntry e : all) {
            if (!picked.contains(e.pkg)) continue;
            if (BackupManager.needsApkPath(adapter.scopeOf(e.pkg)) && !e.backupable()) {
                appendLog("[skip] " + e.pkg + " 取不到 APK 路径");
                continue;
            }
            todo.add(e);
        }
        if (todo.isEmpty()) {
            toast("勾选的应用都不可备份");
            return;
        }
        setBusy(true, "准备备份 " + todo.size() + " 个应用…");
        thread(() -> {
            jobReset(todo.size(), "已备份");
            int done = 0, fail = 0, empty = 0;
            for (int i = 0; i < todo.size(); i++) {
                AppEntry e = todo.get(i);
                final int scope = adapter.scopeOf(e.pkg);
                final String head = "备份 " + (i + 1) + "/" + todo.size() + "：" + e.label
                        + "（" + BackupManager.scopeName(scope) + "）";
                jobBegin(head, i + 1);
                BackupService.progress(this, head);
                runOnUiThread(() -> setBusy(true, head + "\n测量大小…"));
                try {
                    Root.Result r = bm.backup(e, scope, this::onJobLine);
                    if (r.ok()) done++;
                    else if (r.code == 3) {
                        empty++;
                        appendLog("[skip] " + e.pkg + " 所选范围（"
                                + BackupManager.scopeName(scope) + "）没有可备份内容");
                    } else {
                        fail++;
                        appendLog("[err] " + e.pkg + " 退出码 " + r.code);
                    }
                } catch (Exception ex) {
                    fail++;
                    appendLog("[err] " + e.pkg + " " + ex);
                }
                jobFinishApp();
            }
            if (done > 0 && prefs.backupSelf()) {
                BackupService.progress(this, "复制 备份工具箱 安装包…");
                try {
                    bm.copySelf(this::appendLog);
                } catch (Exception ex) {
                    appendLog("[err] 备份自身失败: " + ex);
                }
            }
            BackupService.finish(this);
            final int d = done, f = fail, m = empty;
            final long bytes = jobBytes;
            final long ms = SystemClock.elapsedRealtime() - jobStartMs;
            runOnUiThread(() -> {
                adapter.clearChecked();
                adapter.markBackups(bm.backupSummaries());
                setBusy(false, "备份完成：成功 " + d + "，跳过 " + m + "，失败 " + f
                        + " · 共 " + BackupManager.hb(bytes) + " · 用时 " + hms(ms)
                        + " · 格式 " + BackupManager.fmt(prefs.format()).ext
                        + "\n归档目录 " + bm.displayRoot());
            });
        });
    }

    // ---------- 恢复 ----------

    private void startRestore() {
        if (busy) return;
        if (!rooted) {
            toast(getString(R.string.no_root));
            return;
        }
        Set<String> picked = adapter.checkedPackages();
        if (picked.size() == 0) {
            toast(getString(R.string.nothing_checked));
            return;
        }
        if (picked.size() > 1) {
            toast(getString(R.string.pick_one_restore));
            return;
        }
        final String pkg = picked.iterator().next();
        setBusy(true, "读取 " + pkg + " 的历史备份…");
        thread(() -> {
            final List<BackupManager.Record> recs = bm.listBackups(pkg);
            runOnUiThread(() -> {
                setBusy(false, recs.size() + " 个可用备份（" + pkg + "）");
                if (recs.isEmpty()) {
                    toast(getString(R.string.no_backup_found));
                    return;
                }
                if (recs.size() == 1) {
                    confirmRestore(pkg, recs.get(0));
                    return;
                }
                CharSequence[] labels = new CharSequence[recs.size()];
                for (int i = 0; i < recs.size(); i++) {
                    BackupManager.Record r = recs.get(i);
                    labels[i] = r.label() + "\n含：" + r.partsLabel() + " · " + r.sizeLabel();
                }
                new AlertDialog.Builder(this)
                        .setTitle("选择备份版本")
                        .setItems(labels, (d, which) -> confirmRestore(pkg, recs.get(which)))
                        .setNegativeButton("取消", null)
                        .show();
            });
        });
    }

    private void confirmRestore(final String pkg, final BackupManager.Record rec) {
        final int scope = adapter.scopeOf(pkg);
        boolean any = false;
        for (String p : BackupManager.partsOf(scope)) {
            if (rec.parts.contains(p)) any = true;
        }
        if (!any) {
            appendLog("[skip] " + pkg + " 的归档「" + rec.label() + "」不含范围 "
                    + BackupManager.scopeName(scope) + "（只有 " + rec.partsLabel() + "）");
            toast("该归档不含所选范围：" + BackupManager.scopeName(scope));
            return;
        }
        String extra = scope == BackupManager.SCOPE_APK ? ""
                : "\n（应用未安装时会先装回归档里的 APK，否则数据无处可落）";
        String compat = prefs.compat() ? "\n兼容模式：整文件安装" : "";
        new AlertDialog.Builder(this)
                .setTitle("恢复 " + pkg)
                .setMessage(rec.label() + "\n范围：" + BackupManager.scopeName(scope)
                        + "\n总大小：" + BackupManager.hb(rec.totalBytes(BackupManager.partsOf(scope)))
                        + "（归档体积）"
                        + extra + compat + "\n\n该范围内的当前内容会被归档覆盖，确定继续？")
                .setPositiveButton("开始恢复", (d, w) -> doRestore(pkg, rec, scope))
                .setNegativeButton("取消", null)
                .show();
    }

    private void doRestore(final String pkg, final BackupManager.Record rec, final int scope) {
        final String head = "恢复 " + pkg + "（" + BackupManager.scopeName(scope) + "）…";
        setBusy(true, head);
        thread(() -> {
            jobReset(1, "已恢复");
            jobBegin(head, 1);
            BackupService.progress(this, head);
            boolean ok = false;
            try {
                Root.Result r = bm.restore(pkg, rec, scope, this::onJobLine);
                ok = r.ok();
                appendLog(ok ? "[ok] 恢复完成" : "[err] 恢复失败，退出码 " + r.code);
            } catch (Exception e) {
                appendLog("[err] " + e);
            }
            jobFinishApp();
            BackupService.finish(this);
            final boolean done = ok;
            final long bytes = jobBytes > 0 ? jobBytes : jobDone;
            final long ms = SystemClock.elapsedRealtime() - jobStartMs;
            runOnUiThread(() -> {
                adapter.clearChecked();
                String msg = done
                        ? "恢复完成：" + pkg + " · " + BackupManager.hb(bytes) + " · 用时 " + hms(ms)
                        : "恢复未完成：" + pkg + " · 已处理 " + BackupManager.hb(bytes)
                                + " · 用时 " + hms(ms) + " · 详情见菜单「查看日志」";
                pendingStatus = msg;
                setBusy(false, msg);
                reload();
            });
        });
    }

    private void reload() {
        if (busy) return;
        checkRootThenLoad();
    }

    // ---------- 菜单 ----------

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        menu.add(0, 1, 0, R.string.menu_log);
        menu.add(0, 3, 0, R.string.menu_settings);
        menu.add(0, 2, 0, R.string.menu_about);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        int id = item.getItemId();
        if (id == 1) {
            String text = log.length() == 0 ? "（暂无日志）" : log.toString();
            TextView tv = new TextView(this);
            tv.setTextIsSelectable(true);
            tv.setPadding(24, 24, 24, 24);
            tv.setText(text);
            new AlertDialog.Builder(this)
                    .setTitle("日志")
                    .setView(tv)
                    .setPositiveButton("关闭", null)
                    .setNeutralButton("清空", (d, w) -> {
                        synchronized (log) { log.setLength(0); }
                    })
                    .show();
            return true;
        }
        if (id == 3) {
            startActivity(new Intent(this, SettingsActivity.class));
            return true;
        }
        if (id == 2) {
            new AlertDialog.Builder(this)
                    .setTitle(R.string.app_name)
                    .setMessage("针对 Android 17 重写的应用列表读取（原版反射的 "
                            + "IPackageManager.getInstalledPackages 在 SDK 37 返回类型已变更为 "
                            + "PackageInfoList，故抛 NoSuchMethodError）。\n\n"
                            + "备份格式沿用 .tar.zst，可直接恢复旧版工具生成的归档；"
                            + "换格式后恢复按各归档自己的后缀解包，混着也能恢复。\n"
                            + "每行的四个按钮决定该应用本次备份/恢复的范围："
                            + "全部=apk+data+user_de+user+apk_obb，APK=仅 apk，"
                            + "data=内部数据(CE+DE)，user=外部数据+obb。\n"
                            + "归档目录：" + bm.displayRoot() + "\n"
                            + "需要 root。")
                    .setPositiveButton("关闭", null)
                    .show();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    // ---------- 进度 ----------

    /**
     * 脚本用四类行驱动界面：
     *   SIZE 段名 字节…   动手前把每段大小全部报完，构成分母
     *   PROG 段名 字节    探针每 2 秒报一次本段已处理字节
     *   END  段名         本段结束（极小的段跑不满一个采样周期，靠它推进度）
     *   MARK 文案         当前阶段名，解释进度条为什么 momentarily 不动
     * 设备上的 mksh 只有 32 位算术，所以字节累加一律放在这里做。
     * 这些行不进日志，否则一次长任务能刷出上千行。
     */
    private void onJobLine(String line) {
        if (line == null) return;
        String[] p = line.split(" ");
        if (p.length >= 3 && ("[bk]".equals(p[0]) || "[rs]".equals(p[0]))) {
            if ("SIZE".equals(p[1])) {
                long sum = 0;
                for (int i = 3; i < p.length; i++) {
                    try {
                        sum += Long.parseLong(p[i]);
                    } catch (NumberFormatException ignored) {}
                }
                jobSize(p[2], sum);
                return;
            }
            if ("PROG".equals(p[1])) {
                try {
                    jobProg(p[2], Long.parseLong(p[3]));
                } catch (Exception ignored) {}
                return;
            }
            if ("END".equals(p[1])) {
                jobPartEnd(p[2]);
                return;
            }
            if ("MARK".equals(p[1])) {
                jobPhase = line.substring(p[0].length() + p[1].length() + 2).trim();
                jobUiMs = 0;
                refT = 0;
                refD = jobDone;
                tick();
                return;
            }
            if ("DONE".equals(p[1])) jobSnap();
        }
        appendLog(line);
    }

    private void jobSize(String tag, long bytes) {
        if (jobTags.contains(tag)) return;
        jobTags.add(tag);
        jobSizes.add(bytes);
        jobTotal += bytes;
    }

    private void jobProg(String tag, long bytes) {
        int i = jobTags.indexOf(tag);
        if (i < 0) return;
        long part = jobSizes.get(i);
        if (bytes > part) bytes = part;
        long done = jobBase(i) + bytes;
        if (done <= jobDone) return;
        jobDone = done;
        tick();
    }

    private void jobPartEnd(String tag) {
        int i = jobTags.indexOf(tag);
        if (i < 0) return;
        long done = jobBase(i) + jobSizes.get(i);
        if (done <= jobDone) return;
        jobDone = done;
        // 下一段是另一个压缩进程，跨段的窗口会把「上一段已完成」当成刚跑出来的量
        refT = 0;
        refD = jobDone;
        tick();
    }

    private void jobSnap() {
        if (jobTotal <= jobDone) return;
        jobDone = jobTotal;
        tick();
    }

    /** 段 i 之前所有段的字节和，用于把「本段进度」换算成整个应用的累计进度。 */
    private long jobBase(int i) {
        long b = 0;
        for (int k = 0; k < i; k++) b += jobSizes.get(k);
        return b;
    }

    private void jobReset(int count, String verb) {
        jobCount = count;
        jobApps = 0;
        jobBytes = 0;
        jobVerb = verb;
        jobStartMs = SystemClock.elapsedRealtime();
    }

    private void jobBegin(String head, int index) {
        jobHead = head;
        jobIndex = index;
        jobDone = 0;
        jobTotal = 0;
        jobPhase = "测量大小…";
        jobTags.clear();
        jobSizes.clear();
        refT = 0;
        refD = 0;
    }

    /** 一个应用结束：把它的总量记下来，用来推算后面还没开始的应用。 */
    private void jobFinishApp() {
        if (jobTotal > 0) {
            jobBytes += jobTotal;
            jobApps++;
        }
    }

    private void tick() {
        long now = SystemClock.elapsedRealtime();
        long rate = 0;
        // 取样窗口至少 2 秒：低于这个长度时一次调度抖动就能把速度算成 0
        if (refT > 0 && now - refT >= 2000 && jobDone >= refD) {
            rate = (jobDone - refD) * 1000 / (now - refT);
        }
        if (refT == 0 || now - refT >= 6000 || jobDone < refD) {
            refT = now;
            refD = jobDone;
        }
        long remain = jobTotal > jobDone ? jobTotal - jobDone : 0;
        long appMs = rate > 0 ? remain * 1000 / rate : -1;
        long allMs = -1;
        if (rate > 0 && (jobCount <= 1 || jobApps >= 1 || jobTotal > 0)) {
            // 第一个应用跑完前没有均值可用，先拿本应用的体量当前面的预估：
            // 批量任务从一开始就有「全部剩」，跑完一个后自动换成真实均值。
            long avg = jobApps > 0 ? jobBytes / jobApps : jobTotal;
            long rest = jobCount > jobIndex ? avg * (jobCount - jobIndex) : 0;
            allMs = (remain + rest) * 1000 / rate;
        }
        render(rate, appMs, allMs);
    }

    private void render(long rate, long appMs, long allMs) {
        long now = SystemClock.elapsedRealtime();
        StringBuilder b = new StringBuilder();
        b.append(jobTotal > 0
                ? (int) Math.min(100, jobDone * 100 / jobTotal) + "%" : "大小未知");
        b.append(" · ").append(jobVerb).append(' ')
                .append(BackupManager.hb(jobDone)).append('/').append(BackupManager.hb(jobTotal));
        if (rate > 0) b.append(" · ").append(BackupManager.hb(rate)).append("/s");
        else b.append(" · 测速中");
        if (!jobPhase.isEmpty()) b.append(" · ").append(jobPhase);
        if (jobCount > 1) b.append(" · 累计 ").append(BackupManager.hb(jobBytes + jobDone));
        b.append(" · 已用 ").append(hms(Math.max(0, now - jobStartMs)));
        if (jobCount <= 1) {
            if (appMs >= 0) b.append(" · 还剩 ").append(hms(appMs));
        } else {
            if (appMs >= 0) b.append(" · 本应用剩 ").append(hms(appMs));
            if (allMs >= 0) b.append(" · 全部剩 ").append(hms(allMs));
        }
        final String line = b.toString();
        final int p = jobTotal > 0 ? (int) Math.min(1000, jobDone * 1000 / jobTotal) : 0;
        final String head = jobHead;
        if (now - jobUiMs >= 500) {
            jobUiMs = now;
            runOnUiThread(() -> {
                progBar.setVisibility(View.VISIBLE);
                progBar.setProgress(p);
                showStatus(head + "\n" + line);
            });
        }
        if (now - jobNotifMs >= 1500) {
            jobNotifMs = now;
            BackupService.progress(this, head + "\n" + line);
        }
    }

    private static String hms(long ms) {
        long s = Math.max(0, ms / 1000);
        if (s < 60) return s + " 秒";
        long m = s / 60;
        if (m < 60) return m + " 分 " + (s % 60) + " 秒";
        return m / 60 + " 小时 " + (m % 60) + " 分";
    }

    // ---------- 小工具 ----------

    private void setBusy(boolean b, String msg) {
        busy = b;
        // 界面还看得见时别让它自己熄屏；熄屏后靠 BackupService 的 PARTIAL_WAKE_LOCK 续命
        if (b) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        progBar.setVisibility(b ? View.VISIBLE : View.GONE);
        if (!b) progBar.setProgress(0);
        showStatus(msg);
        adapter.setLocked(b);
        btnBackup.setEnabled(!b);
        btnRestore.setEnabled(!b);
        btnRefresh.setEnabled(!b);
        btnSelectAll.setEnabled(!b);
        btnSort.setEnabled(!b);
    }

    private void showStatus(String base) {
        statusBase = base;
        String root = rooted ? "root 已连接"
                : rootProbing ? "正在等待 root 授权…" : "无 root，授权后点「刷新」";
        long used = adapter.backupBytesTotal();
        status.setText(base + "\n" + root + " · " + adapter.getCount() + " 项"
                + " · 已选 " + adapter.checkedCount()
                + " · " + BackupManager.fmt(prefs.format()).ext + " -" + prefs.level()
                + (used > 0 ? " · 备份占用 " + BackupManager.hb(used) : ""));
    }

    private void appendLog(String line) {
        if (line == null) return;
        synchronized (log) {
            log.append(line).append('\n');
            // 日志只保留尾部，避免长时间运行后内存无上限增长
            while (log.length() > 60000) {
                int cut = log.indexOf("\n", log.length() - 50000);
                if (cut < 0) break;
                log.delete(0, cut + 1);
            }
        }
        persist(line);
    }

    /** 同步落一份到 files/log/run.log，超过上限直接重开，保证有界。 */
    private void persist(String line) {
        try {
            File dir = new File(getFilesDir(), "log");
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            File f = new File(dir, "run.log");
            if (f.length() > 200_000 && !f.delete()) return;
            try (FileOutputStream os = new FileOutputStream(f, true)) {
                String stamp = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
                        .format(new java.util.Date());
                os.write((stamp + " " + line + "\n").getBytes("UTF-8"));
            }
        } catch (Exception ignored) {
            // 日志写不下去不影响备份恢复本身
        }
    }

    private void toast(String s) {
        Toast.makeText(this, TextUtils.isEmpty(s) ? "…" : s, Toast.LENGTH_SHORT).show();
    }

    private void toast(int resId) {
        Toast.makeText(this, resId, Toast.LENGTH_SHORT).show();
    }

    private void thread(Runnable body) {
        Thread t = new Thread(body);
        t.setDaemon(true);
        t.start();
    }
}
