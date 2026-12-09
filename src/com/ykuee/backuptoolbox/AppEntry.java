package com.ykuee.backuptoolbox;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 一个可备份的应用。
 *
 * 列表全部走 PackageManager 公开接口 —— 这正是原版在 Android 17 上坏掉的地方：
 * 它直接反射 IPackageManager.getInstalledPackages(JI)，而该方法的返回类型在
 * SDK 37 已改为 PackageInfoList，于是抛 NoSuchMethodError。
 */
public final class AppEntry {

    public final String pkg;
    public final String label;
    public final String versionName;
    public final long versionCode;
    public final boolean system;
    public final long firstInstall;
    public final long lastUpdate;
    public final String sourceDir;
    public final String apkDir;
    public final List<String> apkNames;
    /** false 表示本机已经卸载、只剩备份可以恢复。 */
    public final boolean installed;

    AppEntry(PackageInfo pi, PackageManager pm) {
        ApplicationInfo ai = pi.applicationInfo;
        this.pkg = pi.packageName;
        this.label = ai == null ? pkg : String.valueOf(ai.loadLabel(pm));
        this.versionName = pi.versionName == null ? "" : pi.versionName;
        this.versionCode = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
        this.system = ai != null && (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        this.firstInstall = pi.firstInstallTime;
        this.lastUpdate = pi.lastUpdateTime;
        this.sourceDir = ai == null ? null : ai.sourceDir;
        this.installed = true;
        String dir = null;
        List<String> names = new ArrayList<>();
        if (sourceDir != null && sourceDir.endsWith(".apk")) {
            String p = sourceDir.substring(0, sourceDir.lastIndexOf('/'));
            dir = p;
            names.add(sourceDir.substring(sourceDir.lastIndexOf('/') + 1));
            String[] splits = ai.splitSourceDirs;
            if (splits != null) {
                for (String s : splits) {
                    if (s == null || !s.endsWith(".apk")) continue;
                    int slash = s.lastIndexOf('/');
                    if (slash > 0 && s.substring(0, slash).equals(p)) {
                        names.add(s.substring(slash + 1));
                    }
                }
            }
        }
        this.apkDir = dir;
        this.apkNames = names;
    }

    /** 已卸载但备份还在：版本号取自备份记录，只用于列出与恢复。 */
    AppEntry(String pkg, String label, String versionName, long versionCode) {
        this.pkg = pkg;
        this.label = label == null || label.isEmpty() ? pkg : label;
        this.versionName = versionName == null ? "" : versionName;
        this.versionCode = versionCode;
        this.system = false;
        this.firstInstall = 0;
        this.lastUpdate = 0;
        this.sourceDir = null;
        this.apkDir = null;
        this.apkNames = new ArrayList<>();
        this.installed = false;
    }

    public boolean backupable() {
        return apkDir != null && !apkNames.isEmpty();
    }

    public String subtitle() {
        String v = versionName.isEmpty()
                ? (versionCode > 0 ? Long.toString(versionCode) : "有备份")
                : versionName + " (" + versionCode + ")";
        // 行内副标题实际只显示得下第一行，所以「已卸载」要放在版本前面
        return (installed ? v : "已卸载 · " + v) + "\n" + pkg;
    }

    static List<AppEntry> load(PackageManager pm, boolean includeSystem) {
        List<PackageInfo> raw = pm.getInstalledPackages(0);
        List<AppEntry> out = new ArrayList<>(raw.size());
        for (PackageInfo pi : raw) {
            AppEntry e = new AppEntry(pi, pm);
            if (e.system && !includeSystem) continue;
            out.add(e);
        }
        android.util.Log.i("BTK17", "raw=" + raw.size() + " kept=" + out.size());
        final Collator col = Collator.getInstance(Locale.CHINA);
        Collections.sort(out, new Comparator<AppEntry>() {
            @Override
            public int compare(AppEntry a, AppEntry b) {
                int c = col.compare(a.label, b.label);
                return c != 0 ? c : a.pkg.compareTo(b.pkg);
            }
        });
        return out;
    }
}
