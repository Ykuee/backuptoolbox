package com.ykuee.backuptoolbox;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.util.Base64;
import android.util.LruCache;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class AppAdapter extends BaseAdapter {

    private final LayoutInflater inflater;
    private final PackageManager pm;
    private final Prefs prefs;
    private final Context ctx;
    private final List<AppEntry> items = new ArrayList<>();
    private final Set<String> checked = new HashSet<>();
    private final Map<String, BackupManager.Summary> marks = new HashMap<>();
    private final Map<String, Integer> scopes = new HashMap<>();
    private final LruCache<String, Drawable> icons =
            new LruCache<String, Drawable>(24 * 1024 * 1024) {
                @Override
                protected int sizeOf(String key, Drawable value) {
                    return 128 * 1024;
                }
            };
    private boolean locked;
    private Runnable onChanged;

    AppAdapter(Context ctx) {
        this.inflater = LayoutInflater.from(ctx);
        this.pm = ctx.getPackageManager();
        this.prefs = new Prefs(ctx);
        this.ctx = ctx.getApplicationContext();
    }

    void setItems(List<AppEntry> next) {
        items.clear();
        items.addAll(next);
        fireChanged();
        notifyDataSetChanged();
    }

    void setLocked(boolean locked) {
        if (this.locked == locked) return;   // 进度每 500ms 刷一次，别每次都重建整屏行
        this.locked = locked;
        notifyDataSetChanged();
    }

    /** 勾选状态变了就回调一次，让主界面刷新「全选」按钮文案。 */
    void setOnChanged(Runnable r) {
        this.onChanged = r;
    }

    private void fireChanged() {
        if (onChanged != null) onChanged.run();
    }

    void markBackups(Map<String, BackupManager.Summary> summaries) {
        marks.clear();
        if (summaries != null) marks.putAll(summaries);
        notifyDataSetChanged();
    }

    BackupManager.Summary summaryOf(String pkg) {
        return marks.get(pkg);
    }

    /** 备份目录里所有归档占用的磁盘字节数，用于状态行的总量。 */
    long backupBytesTotal() {
        long t = 0;
        for (BackupManager.Summary s : marks.values()) t += s.bytes;
        return t;
    }

    /** 本机版本与最新备份版本不一致，用于「置顶不同版本」。 */
    boolean versionDiffers(AppEntry e) {
        BackupManager.Summary s = marks.get(e.pkg);
        if (s == null) return false;
        if (s.versionCode > 0) return s.versionCode != e.versionCode;
        return !s.versionName.isEmpty() && !s.versionName.equals(e.versionName);
    }

    Set<String> checkedPackages() {
        return new HashSet<>(checked);
    }

    void clearChecked() {
        checked.clear();
        fireChanged();
        notifyDataSetChanged();
    }

    int checkedCount() {
        return checked.size();
    }

    /** 当前列表是否已全部勾选（列表为空算未全选）。 */
    boolean allShownChecked() {
        if (items.isEmpty()) return false;
        for (AppEntry e : items) {
            if (!checked.contains(e.pkg)) return false;
        }
        return true;
    }

    void checkAllShown(boolean on) {
        if (locked) return;
        for (AppEntry e : items) {
            if (on) checked.add(e.pkg);
            else checked.remove(e.pkg);
        }
        fireChanged();
        notifyDataSetChanged();
    }

    /**
     * 勾选框独立响应；行内其它区域的点击留给主界面（看这个应用的历史备份）。
     */
    void toggle(String pkg) {
        if (locked) return;
        if (checked.contains(pkg)) checked.remove(pkg);
        else checked.add(pkg);
        fireChanged();
        notifyDataSetChanged();
    }

    int scopeOf(String pkg) {
        Integer s = scopes.get(pkg);
        return s == null ? BackupManager.SCOPE_ALL : s;
    }

    private void setScope(String pkg, int scope) {
        if (locked) return;
        scopes.put(pkg, scope);
        notifyDataSetChanged();
    }

    @Override
    public int getCount() {
        return items.size();
    }

    @Override
    public AppEntry getItem(int pos) {
        return items.get(pos);
    }

    @Override
    public long getItemId(int pos) {
        return pos;
    }

    @Override
    public View getView(int pos, View reuse, ViewGroup parent) {
        View v = reuse != null ? reuse : inflater.inflate(R.layout.item_app, parent, false);
        AppEntry e = items.get(pos);
        CheckBox box = (CheckBox) v.findViewById(R.id.check);
        ImageView icon = (ImageView) v.findViewById(R.id.icon);
        TextView name = (TextView) v.findViewById(R.id.name);
        TextView sub = (TextView) v.findViewById(R.id.sub);
        TextView marked = (TextView) v.findViewById(R.id.marked);

        box.setChecked(checked.contains(e.pkg));
        box.setEnabled(!locked);
        box.setOnClickListener(x -> toggle(e.pkg));

        name.setText(e.label);
        sub.setText(e.subtitle());
        BackupManager.Summary sm = marks.get(e.pkg);
        marked.setText(sm == null ? "" : sm.display(prefs.showTime()));

        int scope = scopeOf(e.pkg);
        bindChip(v.findViewById(R.id.part_all), e.pkg, BackupManager.SCOPE_ALL, scope);
        bindChip(v.findViewById(R.id.part_apk), e.pkg, BackupManager.SCOPE_APK, scope);
        bindChip(v.findViewById(R.id.part_data), e.pkg, BackupManager.SCOPE_DATA, scope);
        bindChip(v.findViewById(R.id.part_user), e.pkg, BackupManager.SCOPE_USER, scope);

        Drawable d = icons.get(e.pkg);
        icon.setTag(e.pkg);
        if (d != null) {
            icon.setImageDrawable(d);
        } else {
            icon.setImageDrawable(pm.getDefaultActivityIcon());
            loadIconLater(e, icon);
        }
        return v;
    }

    private void bindChip(View chip, final String pkg, final int mine, int current) {
        boolean on = current == mine;
        chip.setSelected(on);
        ((TextView) chip).setTextColor(on ? 0xFFFFFFFF : 0x8A000000);
        chip.setOnClickListener(x -> setScope(pkg, mine));
    }

    private void loadIconLater(final AppEntry e, final ImageView view) {
        new Thread(() -> {
            Drawable got;
            try {
                got = pm.getApplicationIcon(e.pkg);
            } catch (PackageManager.NameNotFoundException ex) {
                // 已卸载的应用拿不到图标，退而用备份时复制下来的 !icon!
                got = backupIcon(e.pkg);
            }
            if (got == null) return;
            icons.put(e.pkg, got);
            final Drawable d = got;
            view.post(() -> {
                if (!e.pkg.equals(view.getTag())) return;
                view.setImageDrawable(d);
            });
        }).start();
    }

    /** 备份目录里的 !icon!&lt;pkg&gt; 是 PNG；走 root 取 base64 解回位图（列表里通常只有一两个已卸载项）。 */
    private Drawable backupIcon(String pkg) {
        String base = prefs.customDir() ? prefs.customPath() : BackupManager.APP_BACKUP;
        while (base.length() > 1 && base.endsWith("/")) base = base.substring(0, base.length() - 1);
        String path = base + "/" + pkg + "/!icon!" + pkg;
        try {
            Root.Result r = Root.run("base64 " + BackupManager.sq(path) + " 2>/dev/null\n", null, 15);
            String b64 = r.out.replaceAll("[^A-Za-z0-9+/=]", "");
            if (b64.length() < 100) return null;
            byte[] png = Base64.decode(b64, Base64.DEFAULT);
            Bitmap bmp = BitmapFactory.decodeByteArray(png, 0, png.length);
            return bmp == null ? null : new BitmapDrawable(ctx.getResources(), bmp);
        } catch (Exception ex) {
            return null;
        }
    }
}
