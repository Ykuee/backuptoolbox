package com.ykuee.backuptoolbox;

import android.content.Context;
import android.content.SharedPreferences;

/** 设置页与备份/恢复引擎共用的一份偏好。 */
public final class Prefs {

    public static final int SORT_NAME = 0;
    public static final int SORT_INSTALLED = 1;
    public static final int SORT_UPDATED = 2;
    public static final int SORT_BACKUP = 3;
    public static final String[] SORT_LABELS = {"应用名称", "安装时间", "更新时间", "备份时间"};

    private final SharedPreferences sp;

    Prefs(Context ctx) {
        sp = ctx.getApplicationContext().getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    public int format() {
        return sp.getInt("format", BackupManager.FMT_ZST);
    }

    public void setFormat(int v) {
        sp.edit().putInt("format", v).apply();
    }

    /** 用户想用的等级；各格式上限不同，由引擎再夹一次。 */
    public int level() {
        return clamp(sp.getInt("level", 3), 1, 19);
    }

    public void setLevel(int v) {
        sp.edit().putInt("level", clamp(v, 1, 19)).apply();
    }

    public boolean backupSelf() {
        return sp.getBoolean("self", true);
    }

    public void setBackupSelf(boolean v) {
        sp.edit().putBoolean("self", v).apply();
    }

    public boolean customDir() {
        return sp.getBoolean("custom", false);
    }

    public void setCustomDir(boolean v) {
        sp.edit().putBoolean("custom", v).apply();
    }

    public String customPath() {
        return sp.getString("custom_path", "").trim();
    }

    public void setCustomPath(String v) {
        sp.edit().putString("custom_path", v == null ? "" : v.trim()).apply();
    }

    public boolean backupIcon() {
        return sp.getBoolean("icon", true);
    }

    public void setBackupIcon(boolean v) {
        sp.edit().putBoolean("icon", v).apply();
    }

    public boolean compat() {
        return sp.getBoolean("compat", false);
    }

    public void setCompat(boolean v) {
        sp.edit().putBoolean("compat", v).apply();
    }

    public boolean showTime() {
        return sp.getBoolean("show_time", true);
    }

    public void setShowTime(boolean v) {
        sp.edit().putBoolean("show_time", v).apply();
    }

    public int sortKey() {
        return sp.getInt("sort", SORT_NAME);
    }

    public void setSortKey(int v) {
        sp.edit().putInt("sort", v).apply();
    }

    public boolean sortDesc() {
        return sp.getBoolean("sort_desc", false);
    }

    public void setSortDesc(boolean v) {
        sp.edit().putBoolean("sort_desc", v).apply();
    }

    /** 把「本机版本与备份版本不一致」的条目顶到最前。 */
    public boolean pinDiff() {
        return sp.getBoolean("pin_diff", false);
    }

    public void setPinDiff(boolean v) {
        sp.edit().putBoolean("pin_diff", v).apply();
    }

    public void reset() {
        sp.edit().clear().apply();
    }

    static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
