package com.ykuee.backuptoolbox;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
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

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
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
    private Button btnBackup, btnRestore, btnRefresh, btnSelectAll, btnSort, btnStop;
    private ProgressBar progBar;

    // 进度状态与日志都住在 JobState（进程级），界面只是它的一个观察者：
    // 关掉主界面线程照旧在跑，回来 attach 上就接得上同一条进度。
    private final JobState.Listener jobView = this::applyJob;
    private String jobText = "";
    private int jobBar;

    private final List<AppEntry> all = new ArrayList<>();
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
        btnStop = (Button) findViewById(R.id.btn_stop);
        ListView list = (ListView) findViewById(R.id.list);

        prefs = new Prefs(this);
        JobState.init(this);
        adapter = new AppAdapter(this);
        adapter.setOnChanged(this::updateSelectionBar);
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, pos, id) -> showHistory(adapter.getItem(pos)));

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
        btnStop.setOnClickListener(v -> confirmStop());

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
        // 设置页可能改了格式、目录、显示与排序，回来一律按新偏好重刷
        if (rooted && !bm.toolsReady()) {
            thread(() -> {
                try {
                    bm.ensureTools();
                    JobState.log("[root] 压缩工具已重新释放");
                } catch (Exception e) {
                    JobState.log("[err] 工具重新释放失败: " + e);
                }
            });
        }
        updateSortButton();
        applyFilter();
        if (rooted) refreshBackupMarks();
        showStatus(statusBase);
        // attach 放最后：有任务在跑的话，它回灌的快照会直接顶掉上面那句状态行
        JobState.attach(jobView);
    }

    @Override
    protected void onPause() {
        JobState.detach(jobView);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        JobState.detach(jobView);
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
                mergeOrphans(backed);
                adapter.markBackups(backed);
                applyFilter();
                showStatus(statusBase);   // 补完已卸载条目后，项数与占用一起刷新
            });
        });
    }

    /**
     * 备份里还有、本机却已经卸载的包补成条目。
     * 首次启动时列表先于 root 探测出来，那时拿不到备份摘要；探测完再补一遍，
     * 不必等用户点「刷新」。是否真的卸载以 PackageManager 为准——列表在
     * 「只看用户应用」时会漏掉系统应用，不能拿列表反推。
     */
    private void mergeOrphans(Map<String, BackupManager.Summary> backed) {
        if (backed == null) return;
        Set<String> have = new HashSet<>();
        for (AppEntry e : all) have.add(e.pkg);
        for (BackupManager.Summary sm : backed.values()) {
            if (have.contains(sm.pkg)) continue;
            try {
                getPackageManager().getPackageInfo(sm.pkg, 0);
                continue;
            } catch (Exception ignored) {
                // 查不到 = 已卸载
            }
            all.add(new AppEntry(sm.pkg, sm.name, sm.versionName, sm.versionCode));
            have.add(sm.pkg);
        }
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
            final int installed = next.size();
            appendLog("[list] " + installed + " 项，含系统应用=" + withSystem);
            runOnUiThread(() -> {
                all.clear();
                all.addAll(next);
                // 已卸载但留有备份的应用也要列出来，否则那批归档在界面上就没有恢复入口
                mergeOrphans(backed);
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
            JobState.reset(todo.size(), "已备份");
            int done = 0, fail = 0, empty = 0;
            for (int i = 0; i < todo.size(); i++) {
                if (JobState.cancelled()) break;
                AppEntry e = todo.get(i);
                final int scope = adapter.scopeOf(e.pkg);
                final String head = "备份 " + (i + 1) + "/" + todo.size() + "：" + e.label
                        + "（" + BackupManager.scopeName(scope) + "）";
                JobState.begin(head, i + 1);
                try {
                    Root.Result r = bm.backup(e, scope, JobState::onLine);
                    if (r.ok()) done++;
                    else if (JobState.cancelled()) {
                        // 被停止打断的这条不算失败
                    } else if (r.code == 3) {
                        empty++;
                        appendLog("[skip] " + e.pkg + " 所选范围（"
                                + BackupManager.scopeName(scope) + "）没有可备份内容");
                    } else {
                        fail++;
                        appendLog("[err] " + e.pkg + " 退出码 " + r.code);
                    }
                } catch (Exception ex) {
                    if (!JobState.cancelled()) {
                        fail++;
                        appendLog("[err] " + e.pkg + " " + ex);
                    }
                }
                JobState.finishApp();
            }
            final boolean stopped = JobState.cancelled();
            if (done > 0 && prefs.backupSelf() && !stopped) {
                JobState.mark("复制 备份工具箱 安装包…");
                try {
                    bm.copySelf(JobState::log);
                } catch (Exception ex) {
                    appendLog("[err] 备份自身失败: " + ex);
                }
            }
            final String msg = stopped
                    ? "已停止：本次备份 " + done + " 个应用"
                            + (fail > 0 ? "，失败 " + fail : "")
                            + " · 共 " + BackupManager.hb(JobState.bytesSum())
                            + " · 用时 " + JobState.hms(JobState.elapsedMs())
                    : "备份完成：成功 " + done + "，跳过 " + empty + "，失败 " + fail
                            + " · 共 " + BackupManager.hb(JobState.bytesSum())
                            + " · 用时 " + JobState.hms(JobState.elapsedMs())
                            + " · 格式 " + BackupManager.fmt(prefs.format()).ext
                            + "\n归档目录 " + bm.displayRoot();
            // 收尾文案交给 JobState：界面可能已经不在了，等下一个 attach 的人取走
            JobState.end(msg, true);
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
                pickRecord(pkg, "选择备份版本", recs);
            });
        });
    }

    /** 点一行应用：列出它的全部历史备份（时间、版本、含哪些段、体积），点一条就恢复成那个版本。 */
    private void showHistory(final AppEntry e) {
        if (busy) return;
        if (!rooted) {
            toast(getString(R.string.no_root));
            return;
        }
        final String prev = statusBase;
        setBusy(true, "读取「" + e.label + "」的历史备份…");
        thread(() -> {
            final List<BackupManager.Record> recs = bm.listBackups(e.pkg);
            runOnUiThread(() -> {
                setBusy(false, prev);
                if (recs.isEmpty()) {
                    toast(getString(R.string.no_backup_found));
                    return;
                }
                pickRecord(e.pkg, e.label + " 的历史备份", recs);
            });
        });
    }

    private void pickRecord(final String pkg, String title,
                            final List<BackupManager.Record> recs) {
        CharSequence[] labels = new CharSequence[recs.size()];
        for (int i = 0; i < recs.size(); i++) {
            BackupManager.Record r = recs.get(i);
            labels[i] = r.label() + "\n含：" + r.partsLabel() + " · " + r.sizeLabel();
        }
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setItems(labels, (d, which) -> confirmRestore(pkg, recs.get(which)))
                .setNegativeButton("取消", null)
                .show();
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
            JobState.reset(1, "已恢复");
            JobState.begin(head, 1);
            boolean ok = false;
            try {
                Root.Result r = bm.restore(pkg, rec, scope, JobState::onLine);
                ok = r.ok();
                if (!JobState.cancelled()) {
                    appendLog(ok ? "[ok] 恢复完成" : "[err] 恢复失败，退出码 " + r.code);
                }
            } catch (Exception e) {
                if (!JobState.cancelled()) appendLog("[err] " + e);
            }
            JobState.finishApp();
            long b = JobState.bytesSum();
            if (b == 0) b = JobState.doneBytes();
            final String size = BackupManager.hb(b);
            final String took = JobState.hms(JobState.elapsedMs());
            final String msg;
            if (JobState.cancelled()) {
                appendLog("[stop] 恢复已停止");
                msg = "恢复已停止：" + pkg + " · 已处理 " + size + " · 用时 " + took;
            } else {
                msg = ok
                        ? "恢复完成：" + pkg + " · " + size + " · 用时 " + took
                        : "恢复未完成：" + pkg + " · 已处理 " + size
                                + " · 用时 " + took + " · 详情见菜单「查看日志」";
            }
            JobState.end(msg, true);
        });
    }

    // ---------- 清理历史备份 ----------

    /**
     * 规则式清理：每个应用保留最近 N 次，另可整删已卸载应用的残留。
     * 先扫一遍把「要删几条、能空出多少」算给用户看，确认后才动文件。
     */
    private void showCleanupDialog() {
        if (busy) return;
        if (!rooted) {
            toast(getString(R.string.no_root));
            return;
        }
        final String prev = statusBase;
        setBusy(true, "统计历史备份…");
        thread(() -> {
            final Map<String, BackupManager.AppBackups> scan = bm.scanBackups();
            final Set<String> gone = new HashSet<>();
            for (String p : scan.keySet()) {
                try {
                    getPackageManager().getPackageInfo(p, 0);
                } catch (Exception e) {
                    gone.add(p);   // 包已经不在了，目录里只剩备份残留
                }
            }
            runOnUiThread(() -> {
                setBusy(false, prev);
                if (scan.isEmpty()) {
                    toast("备份目录里没有可清理的备份");
                    return;
                }
                buildCleanupDialog(scan, gone);
            });
        });
    }

    private void buildCleanupDialog(final Map<String, BackupManager.AppBackups> scan,
                                    final Set<String> gone) {
        final int pad = (int) (12 * getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, 0);

        TextView intro = new TextView(this);
        intro.setText("每个应用只保留最近的若干次备份，更早的删除。删掉之后无法找回。");
        box.addView(intro);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, pad / 2, 0, 0);
        TextView lead = new TextView(this);
        lead.setText("每个应用保留最近");
        row.addView(lead);
        final EditText num = new EditText(this);
        num.setInputType(InputType.TYPE_CLASS_NUMBER);
        num.setText("1");
        num.setSelectAllOnFocus(true);
        num.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                (int) (56 * getResources().getDisplayMetrics().density),
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(pad / 2, 0, pad / 2, 0);
        row.addView(num, lp);
        TextView tail = new TextView(this);
        tail.setText("次备份");
        row.addView(tail);
        box.addView(row);

        final CheckBox orphan = new CheckBox(this);
        orphan.setText("删除已卸载应用的备份（" + gone.size() + " 个）");
        orphan.setChecked(!gone.isEmpty());
        orphan.setEnabled(!gone.isEmpty());
        box.addView(orphan);

        final TextView preview = new TextView(this);
        preview.setPadding(0, pad / 2, 0, 0);
        box.addView(preview);

        final Runnable recalc = () -> {
            long[] plan = cleanupPlan(scan, gone, keepOf(num), orphan.isChecked());
            preview.setText(plan[0] == 0
                    ? "当前设置下没有可清理的备份"
                    : "将删除 " + plan[0] + " 条记录 · 释放约 " + BackupManager.hb(plan[1]));
        };
        num.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { recalc.run(); }
            @Override public void afterTextChanged(Editable s) {}
        });
        orphan.setOnCheckedChangeListener((v, on) -> recalc.run());
        recalc.run();

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("清理历史备份")
                .setView(box)
                .setPositiveButton("开始清理", null)
                .setNegativeButton("取消", null)
                .create();
        dlg.setOnShowListener(x -> dlg.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    long[] plan = cleanupPlan(scan, gone, keepOf(num), orphan.isChecked());
                    if (plan[0] == 0) {
                        toast("没有可清理的备份");
                        return;
                    }
                    dlg.dismiss();
                    doCleanup(scan, gone, keepOf(num), orphan.isChecked());
                }));
        dlg.show();
    }

    private static int keepOf(EditText num) {
        int v;
        try {
            v = Integer.parseInt(num.getText().toString().trim());
        } catch (NumberFormatException e) {
            v = 1;
        }
        return Prefs.clamp(v, 1, 99);
    }

    /** [0]=要删的记录条数，[1]=预计释放的字节数。 */
    private long[] cleanupPlan(Map<String, BackupManager.AppBackups> scan, Set<String> gone,
                               int keep, boolean dropGone) {
        long recs = 0;
        long bytes = 0;
        for (BackupManager.AppBackups ab : scan.values()) {
            if (dropGone && gone.contains(ab.pkg)) {
                recs += ab.byTs.size();
                bytes += ab.bytesOf(ab.byTs.keySet());
                continue;
            }
            List<Long> ts = ab.times();
            for (int i = 0; i < ts.size() - keep; i++) {
                recs++;
                Long b = ab.byTs.get(ts.get(i));
                if (b != null) bytes += b;
            }
        }
        return new long[]{recs, bytes};
    }

    private void doCleanup(final Map<String, BackupManager.AppBackups> scan,
                           final Set<String> gone, final int keep, final boolean dropGone) {
        setBusy(true, "正在清理…");
        thread(() -> {
            long freed = 0;
            int recs = 0;
            int fail = 0;
            for (BackupManager.AppBackups ab : scan.values()) {
                boolean whole = dropGone && gone.contains(ab.pkg);
                List<Long> drop = new ArrayList<>();
                if (whole) {
                    drop.addAll(ab.byTs.keySet());
                } else {
                    List<Long> ts = ab.times();
                    for (int i = 0; i < ts.size() - keep; i++) drop.add(ts.get(i));
                }
                if (drop.isEmpty()) continue;
                try {
                    Root.Result r = bm.deleteRecords(ab, drop, whole);
                    if (!r.ok()) {
                        fail++;
                        appendLog("[err] 清理 " + ab.pkg + " 退出码 " + r.code);
                        continue;
                    }
                    recs += drop.size();
                    freed += ab.bytesOf(drop);
                } catch (Exception e) {
                    fail++;
                    appendLog("[err] 清理 " + ab.pkg + " 失败: " + e);
                }
            }
            final String msg = "已清理 " + recs + " 条备份 · 释放 " + BackupManager.hb(freed)
                    + (fail > 0 ? " · " + fail + " 个应用失败，详见日志" : "");
            appendLog("[clean] " + msg);
            final Map<String, BackupManager.Summary> backed = bm.backupSummaries();
            runOnUiThread(() -> {
                adapter.markBackups(backed);
                applyFilter();
                setBusy(false, msg);
                toast(msg);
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
        menu.add(0, 4, 0, R.string.menu_cleanup);
        menu.add(0, 3, 0, R.string.menu_settings);
        menu.add(0, 2, 0, R.string.menu_about);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        int id = item.getItemId();
        if (id == 4) {
            showCleanupDialog();
            return true;
        }
        if (id == 1) {
            String text = JobState.logText();
            TextView tv = new TextView(this);
            tv.setTextIsSelectable(true);
            tv.setPadding(24, 24, 24, 24);
            tv.setText(text.isEmpty() ? "（暂无日志）" : text);
            new AlertDialog.Builder(this)
                    .setTitle("日志")
                    .setView(tv)
                    .setPositiveButton("关闭", null)
                    .setNeutralButton("清空", (d, w) -> JobState.clearLog())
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
     * JobState 的回调，跑在主线程。attach 回来时、以及任务每推进一步时都会被调，
     * 所以「回到界面接上进度」和「进度刷新」走的是同一条路径。
     */
    private void applyJob(JobState.Snapshot s) {
        if (s.finish != null) pendingStatus = s.finish;
        if (s.running) {
            if (s.head.isEmpty()) jobText = s.line;
            else if (s.line.isEmpty()) jobText = s.head;   // 刚开始测量大小，还没有进度行
            else jobText = s.head + "\n" + s.line;
            jobBar = s.bar;
            setBusy(true, jobText);
            return;
        }
        jobText = "";
        jobBar = 0;
        setBusy(false, s.finish != null ? s.finish : statusBase);
        // 归档多了或变了就补一次刷新；pendingStatus 会把完成文案再贴回去，不被刷新顶掉
        if (s.reload) {
            adapter.clearChecked();
            reload();
        }
    }


    // ---------- 小工具 ----------

    /**
     * 界面加锁。任务在跑时一律以 JobState 为准：b 传 false 也不会解锁，
     * 否则一次列表刷新就会把还在跑的任务「解除」，让人以为能再点一次备份。
     */
    private void setBusy(boolean b, String msg) {
        boolean job = JobState.isRunning();
        busy = b || job;
        // 界面还看得见时别让它自己熄屏；熄屏后靠 BackupService 的 PARTIAL_WAKE_LOCK 续命
        if (busy) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        progBar.setVisibility(busy ? View.VISIBLE : View.GONE);
        progBar.setProgress(job ? jobBar : 0);
        showStatus(job ? jobText : msg);
        adapter.setLocked(busy);
        btnBackup.setEnabled(!busy);
        btnRestore.setEnabled(!busy);
        btnRefresh.setEnabled(!busy);
        btnSelectAll.setEnabled(!busy);
        btnSort.setEnabled(!busy);
        btnStop.setVisibility(job ? View.VISIBLE : View.GONE);
        btnStop.setEnabled(job && !JobState.cancelled());
    }

    /** 停止只影响正在跑的任务：已完成的归档逐个落地，当前这个应用半截的 .part 丢弃。 */
    private void confirmStop() {
        if (!JobState.isRunning() || JobState.cancelled()) return;
        new AlertDialog.Builder(this)
                .setTitle("停止任务")
                .setMessage("正在打包的这个应用会丢弃半截归档，已完成的备份保留。")
                .setPositiveButton("停止", (d, w) -> {
                    if (!JobState.isRunning()) return;   // 弹窗期间任务刚好收尾
                    JobState.requestCancel();
                    JobState.mark("正在停止…");
                    appendLog("[stop] 请求停止，正在终止打包进程");
                    thread(() -> bm.stop());
                })
                .setNegativeButton("继续", null)
                .show();
    }

    private void showStatus(String base) {
        statusBase = base;
        String root = rooted ? "root 已连接"
                : rootProbing ? "正在等待 root 授权…" : "无 root，授权后点「刷新」";
        long used = adapter.backupBytesTotal();
        int gone = 0;
        for (AppEntry e : all) if (!e.installed) gone++;
        status.setText(base + "\n" + root + " · " + adapter.getCount() + " 项"
                + (gone > 0 ? "（已卸载 " + gone + "）" : "")
                + " · 已选 " + adapter.checkedCount()
                + " · " + BackupManager.fmt(prefs.format()).ext + " -" + prefs.level()
                + (used > 0 ? " · 备份占用 " + BackupManager.hb(used) : ""));
    }

    /** 日志本体住在 JobState（进程级）：界面重建之后，还在跑的任务不会把日志丢掉。 */
    private void appendLog(String line) {
        JobState.log(line);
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
