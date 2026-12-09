package com.ykuee.backuptoolbox;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 备份目录结构与文件名沿用原版，历史备份可被新工具直接读取恢复：
 *   BackupToolkit/AppBackup/&lt;pkg&gt;/&lt;ts&gt;-apk.tar.zst
 *                                                  &lt;ts&gt;-data.tar.zst
 *                                                  &lt;ts&gt;-user.tar.zst
 *                                                  &lt;ts&gt;-user_de.tar.zst
 *                                                  &lt;ts&gt;-apk_obb.tar.zst
 *                                                  !icon!&lt;pkg&gt;
 *                                                  !BackupInfo!&lt;pkg&gt;.json
 * 压缩格式可切换，恢复时按归档自身的后缀解包，混合格式的旧档也能读。
 */
public final class BackupManager {

    public static final String MEDIA_ROOT = "/data/media/0/BackupToolkit";
    public static final String APP_BACKUP = MEDIA_ROOT + "/AppBackup";
    /** 正在跑的脚本把自己的 pid 写在这里，停止按钮按这棵树杀。 */
    static final String PID_FILE = "/data/local/tmp/btk17.pid";
    public static final String SD_ROOT = "/storage/emulated/0/BackupToolkit";

    public static final int SCOPE_ALL = 0;
    public static final int SCOPE_APK = 1;
    public static final int SCOPE_DATA = 2;
    public static final int SCOPE_USER = 3;

    public static final int FMT_TAR = 0;
    public static final int FMT_LZ4 = 1;
    public static final int FMT_ZST = 2;
    public static final int FMT_GZ = 3;
    public static final int FMT_XZ = 4;

    /** 一种归档格式：后缀、界面文案、等级上限，以及设备侧的压缩/解压器。 */
    public static final class Fmt {
        public final int id;
        public final String ext;
        public final String label;
        public final int maxLevel;
        private final String compress;
        private final String dec;

        Fmt(int id, String ext, String label, int maxLevel, String compress, String dec) {
            this.id = id;
            this.ext = ext;
            this.label = label;
            this.maxLevel = maxLevel;
            this.compress = compress;
            this.dec = dec;
        }
    }

    static final Fmt[] FMTS = {
            new Fmt(FMT_TAR, ".tar", ".tar (最快，不压缩)", 0, "cat", "cat"),
            new Fmt(FMT_LZ4, ".tar.lz4", ".tar.lz4 (快，低压缩)", 9, "lz4 -q -\"$LVL\" -c", "lz4 -dc"),
            new Fmt(FMT_ZST, ".tar.zst", ".tar.zst (快，高压缩)", 19, "$Z -q -\"$LVL\" -c", "$Z -dc"),
            new Fmt(FMT_GZ, ".tar.gz", ".tar.gz (慢，高压缩)", 9, "gzip -\"$LVL\" -c", "gzip -dc"),
            new Fmt(FMT_XZ, ".tar.xz", ".tar.xz (最慢，最高压缩)", 9, "xz -\"$LVL\" -c", "xz -dc"),
    };

    static Fmt fmt(int id) {
        for (Fmt f : FMTS) if (f.id == id) return f;
        return FMTS[FMT_ZST];
    }

    /** data 段含 CE 与 DE，user 段含外部数据与 obb，与旧版归档一一对应。 */
    public static String[] partsOf(int scope) {
        switch (scope) {
            case SCOPE_APK: return new String[] {"apk"};
            case SCOPE_DATA: return new String[] {"data", "user_de"};
            case SCOPE_USER: return new String[] {"user", "apk_obb"};
            default: return new String[] {"apk", "data", "user_de", "user", "apk_obb"};
        }
    }

    public static String scopeName(int scope) {
        switch (scope) {
            case SCOPE_APK: return "APK";
            case SCOPE_DATA: return "data";
            case SCOPE_USER: return "user";
            default: return "全部";
        }
    }

    private static boolean has(String[] parts, String tag) {
        for (String p : parts) if (p.equals(tag)) return true;
        return false;
    }

    /** 字节数的人读写法；界面上所有大小都走这里，避免各处格式不一致。 */
    public static String hb(long n) {
        if (n < 0) n = 0;
        if (n >= 1073741824L) return String.format(Locale.US, "%.2f GB", n / 1073741824.0);
        if (n >= 1048576L) return String.format(Locale.US, "%.1f MB", n / 1048576.0);
        if (n >= 1024L) return String.format(Locale.US, "%.0f KB", n / 1024.0);
        return n + " B";
    }

    /** 只有要备份 APK 段时才需要拿得到 APK 路径。 */
    public static boolean needsApkPath(int scope) {
        return has(partsOf(scope), "apk");
    }

    /** &lt;毫秒&gt;-&lt;段名&gt;.tar[.&lt;压缩&gt;] */
    private static final Pattern ARCHIVE =
            Pattern.compile("([0-9]+)-([A-Za-z_]+)\\.tar(?:\\.([A-Za-z0-9]+))?");

    public static final class Record {
        public final long time;
        public final String name;
        public final String versionName;
        public final long versionCode;
        /** 段名 → 目录里真实存在的归档文件名。 */
        public final Map<String, String> files = new HashMap<>();
        /** 段名 → 归档在磁盘上的字节数（压缩后体积）。 */
        public final Map<String, Long> bytesOf = new HashMap<>();
        public final Set<String> parts = files.keySet();

        Record(long time, String name, String versionName, long versionCode) {
            this.time = time;
            this.name = name;
            this.versionName = versionName;
            this.versionCode = versionCode;
        }

        public String file(String part) {
            return files.get(part);
        }

        /** 这条备份在磁盘上占用的总字节数。 */
        public long totalBytes() {
            long t = 0;
            for (Long v : bytesOf.values()) if (v != null) t += v;
            return t;
        }

        /** 指定恢复范围会读多少字节——进度分母就是这个数。 */
        public long totalBytes(String[] want) {
            long t = 0;
            for (String p : want) {
                Long v = bytesOf.get(p);
                if (v != null) t += v;
            }
            return t;
        }

        public String sizeLabel() {
            return hb(totalBytes());
        }

        public String label() {
            String stamp = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
                    .format(new java.util.Date(time));
            String v = versionName.isEmpty()
                    ? (versionCode > 0 ? Long.toString(versionCode) : "")
                    : versionName;
            return v.isEmpty() ? stamp : stamp + "  " + v + " (" + versionCode + ")";
        }

        public String partsLabel() {
            StringBuilder s = new StringBuilder();
            for (String p : new String[] {"apk", "data", "user_de", "user", "apk_obb"}) {
                if (files.containsKey(p)) {
                    if (s.length() > 0) s.append('+');
                    s.append(p);
                }
            }
            return s.toString();
        }
    }

    private final Context ctx;
    private final Prefs prefs;
    private String zstd;

    BackupManager(Context ctx) {
        this.ctx = ctx;
        this.prefs = new Prefs(ctx);
    }

    Prefs prefs() {
        return prefs;
    }

    // ---------- 目录 ----------

    /** 归档根目录；开启自定义备份目录后改用它填的路径。 */
    public String appBackup() {
        String c = prefs.customDir() ? prefs.customPath() : "";
        if (c.isEmpty()) return APP_BACKUP;
        while (c.length() > 1 && c.endsWith("/")) c = c.substring(0, c.length() - 1);
        return c;
    }

    public String displayRoot() {
        String c = prefs.customDir() ? prefs.customPath() : "";
        return c.isEmpty() ? SD_ROOT : appBackup();
    }

    /** 备份自身的 APK 落到哪儿：自定义目录时留在目录内，默认布局放归档根目录同级。 */
    private String selfDir() {
        String p = appBackup();
        if (prefs.customDir()) return p;
        int i = p.lastIndexOf('/');
        return i > 0 ? p.substring(0, i) : p;
    }

    /** /data/media 下的东西才需要 sdcardfs 的属主与上下文。 */
    private static boolean isMedia(String path) {
        return path.startsWith("/data/media/");
    }

    private static String ownerFix(String target) {
        return "chown -R 1023:1023 " + sq(target) + "\n"
                + "find " + sq(target) + " -type d -exec chmod 0770 {} +\n"
                + "find " + sq(target) + " -type f -exec chmod 0660 {} +\n"
                + "restorecon -R " + sq(target) + " 2>/dev/null\n";
    }

    /** 把 zstd 释放到私有目录并加可执行位；root 侧可直接执行该路径。 */
    void ensureTools() throws IOException, InterruptedException {
        File dir = new File(ctx.getFilesDir(), "bin");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建 " + dir);
        File out = new File(dir, "zstd");
        if (!out.isFile() || out.length() == 0) {
            try (InputStream in = ctx.getAssets().open("zstd-arm64-v8a");
                 FileOutputStream os = new FileOutputStream(out)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            }
        }
        if (out.length() < 100_000) throw new IOException("zstd 释放不完整：" + out.length() + " 字节");
        zstd = out.getAbsolutePath();
        Root.run("chmod 755 " + sq(zstd) + "\n", null, 15);
    }

    /** 删除释放出来的工具与缓存，让下次重新释放（设置页的「重置环境」）。 */
    void resetTools() {
        File dir = new File(ctx.getFilesDir(), "bin");
        File[] kids = dir.listFiles();
        if (kids != null) for (File f : kids) f.delete();
        File[] cache = ctx.getCacheDir().listFiles();
        if (cache != null) for (File f : cache) f.delete();
        zstd = null;
    }

    boolean toolsReady() {
        return zstd != null;
    }

    private String zstdVar() {
        return sq(zstd == null ? "" : zstd);
    }

    // ---------- 能力探测 ----------

    /**
     * 设备上真能压缩出结果的格式。lz4/xz 这类系统里没二进制的会被排除，
     * 只支持解包的分析不算可用。探测不到（无 root）时返回 null，界面按全放开处理。
     */
    Set<Integer> availableFormats() {
        if (zstd == null) return null;
        StringBuilder s = new StringBuilder();
        s.append("LVL=1\n");
        s.append("Z=").append(zstdVar()).append("\n");
        s.append("T=/data/local/tmp/btk17.probe\n");
        s.append("rm -rf \"$T\"; mkdir -p \"$T\" || exit 0\n");
        s.append("echo aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa > \"$T/in\"\n");
        for (Fmt f : FMTS) {
            s.append("if { cat \"$T/in\" | ").append(f.compress).append(" > \"$T/o")
                    .append(f.id).append("\"; } 2>/dev/null && [ -s \"$T/o")
                    .append(f.id).append("\" ]; then echo OK").append(f.id).append("; fi\n");
        }
        s.append("rm -rf \"$T\"\n");
        try {
            Root.Result r = Root.run(s.toString(), null, 30);
            Set<Integer> out = new HashSet<>();
            for (String line : r.out.split("\n")) {
                String t = line.trim();
                if (t.startsWith("OK") && t.length() == 3) {
                    try {
                        out.add(Integer.parseInt(t.substring(2)));
                    } catch (NumberFormatException ignored) {}
                }
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    // ---------- 读取已有备份 ----------

    /**
     * 遍历备份根目录：每个应用一段，# 行是包名，J 行是索引原文，
     * B 行是「时间戳:字节」全表。
     * 大小必须在设备上用 awk 累加：mksh 的 $(( )) 是 32 位的，
     * 单个大归档就能溢出，awk 用双精度浮点，2^53 以内是精确的。
     */
    private String scanScript() {
        return "R=" + sq(appBackup()) + "\n"
                + "[ -d \"$R\" ] || exit 0\n"
                + "BZ() { printf B; stat -c '%s|%n' \"$1\"* 2>/dev/null | awk -F'|' "
                + "'{ t=$2; sub(/^.*\\//, \"\", t); sub(/-.*/, \"\", t);"
                + " if (t ~ /^[0-9]+$/) s[t] += $1 } END {"
                + " for (k in s) printf \"%s:%.0f \", k, s[k] }'; printf '\\n'; }\n"
                + "for d in \"$R\"/*/; do\n"
                + "  [ -d \"$d\" ] || continue\n"
                + "  p=${d%/}; p=${p##*/}\n"
                + "  echo \"#$p\"\n"
                + "  echo \"J$(cat \"$d!BackupInfo!$p.json\" 2>/dev/null | tr -d '\\n\\r')\"\n"
                + "  BZ \"$d\"\n"
                + "done\n";
    }

    /** 已有备份的应用及其最新一条备份的版本、日期与磁盘占用，用于列表打标。 */
    Map<String, Summary> backupSummaries() {
        Map<String, Summary> out = new HashMap<>();
        try {
            Root.Result r = Root.run(scanScript(), null, 60);
            String pkg = null;
            String json = "";
            for (String raw : r.out.split("\n")) {
                String line = raw.trim();
                if (line.isEmpty()) continue;
                char k = line.charAt(0);
                if (k == '#') {
                    pkg = line.substring(1);
                    json = "";
                } else if (k == 'J' && pkg != null) {
                    json = line.substring(1);
                } else if (k == 'B' && pkg != null) {
                    Summary s = pick(pkg, json, line.substring(1));
                    if (s != null) out.put(pkg, s);
                    pkg = null;
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    /** 设备侧只保证「时间戳:字节」的空格分隔串，这里解析成记录表并给出总量。 */
    private static Map<Long, Long> parseSizes(String text) {
        Map<Long, Long> map = new HashMap<>();
        for (String pair : text.trim().split(" ")) {
            int i = pair.indexOf(':');
            if (i <= 0) continue;
            try {
                map.put(Long.parseLong(pair.substring(0, i)),
                        Long.parseLong(pair.substring(i + 1)));
            } catch (NumberFormatException ignored) {}
        }
        return map;
    }

    /** 取「确实有归档」的最新一条记录；没有 BackupInfo 时只按归档时间戳。 */
    private static Summary pick(String pkg, String json, String sizes) {
        Map<Long, Long> byTs = parseSizes(sizes);
        long newestFile = 0;
        long total = 0;
        for (Map.Entry<Long, Long> en : byTs.entrySet()) {
            if (en.getValue() == null) continue;
            total += en.getValue();
            if (en.getKey() > newestFile) newestFile = en.getKey();
        }
        if (newestFile == 0) return null;
        long best = newestFile;
        String name = "";
        String versionName = "";
        long versionCode = 0;
        try {
            JSONArray arr = new JSONObject(json).optJSONArray("backupList");
            if (arr != null) {
                best = 0;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject r = arr.optJSONObject(i);
                    if (r == null) continue;
                    long t = r.optLong("backupTime", 0);
                    if (t <= best || !byTs.containsKey(t)) continue;
                    best = t;
                    name = r.optString("name", "");
                    versionName = r.optString("versionName", "");
                    versionCode = r.optLong("versionCode", 0);
                }
                if (best == 0) best = newestFile;
            }
        } catch (Exception ignored) {}
        return new Summary(pkg, best, name, versionName, versionCode, total);
    }

    // ---------- 清理历史备份 ----------

    /** 清理用：一个应用的全部备份记录（时间戳→占用字节）与索引原文。 */
    static final class AppBackups {

        final String pkg;
        final String json;
        /** 时间戳升序。 */
        final TreeMap<Long, Long> byTs = new TreeMap<>();

        AppBackups(String pkg, String json) {
            this.pkg = pkg;
            this.json = json;
        }

        /** 旧到新。 */
        List<Long> times() {
            return new ArrayList<>(byTs.keySet());
        }

        long bytesOf(Collection<Long> ts) {
            long t = 0;
            for (Long k : ts) {
                Long v = byTs.get(k);
                if (v != null) t += v;
            }
            return t;
        }

        /**
         * 去掉这些时间戳后的索引；一条不剩时返回 null（调用方连索引与图标一起删）。
         * 顺带丢掉「索引里有、归档已经没了」的死条目——它们在界面上本来就不显示。
         */
        JSONObject prune(Collection<Long> drop) {
            JSONObject o;
            try {
                o = new JSONObject(json);
                JSONArray arr = o.optJSONArray("backupList");
                JSONArray keep = new JSONArray();
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject r = arr.optJSONObject(i);
                        if (r == null) continue;
                        long t = r.optLong("backupTime", 0);
                        if (drop.contains(t) || !byTs.containsKey(t)) continue;
                        keep.put(r);
                    }
                }
                if (keep.length() == 0) return null;
                o.put("backupList", keep);
            } catch (Exception e) {
                return null;
            }
            return o;
        }
    }

    /** 每个应用的全部备份记录，给清理功能算账：哪些该删、删了能空出多少。 */
    Map<String, AppBackups> scanBackups() {
        Map<String, AppBackups> out = new LinkedHashMap<>();
        try {
            Root.Result r = Root.run(scanScript(), null, 60);
            String pkg = null;
            String json = "";
            for (String raw : r.out.split("\n")) {
                String line = raw.trim();
                if (line.isEmpty()) continue;
                char k = line.charAt(0);
                if (k == '#') {
                    pkg = line.substring(1);
                    json = "";
                } else if (k == 'J' && pkg != null) {
                    json = line.substring(1);
                } else if (k == 'B' && pkg != null) {
                    AppBackups ab = new AppBackups(pkg, json);
                    ab.byTs.putAll(parseSizes(line.substring(1)));
                    out.put(pkg, ab);
                    pkg = null;
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    /**
     * 删掉一个应用里指定的若干条备份，并同步改写索引；
     * 索引一条不剩时连索引、图标和空目录一起清掉。
     * wholeDir 给已卸载的应用用：整个目录都是我们的残留，直接移除。
     */
    Root.Result deleteRecords(AppBackups ab, Collection<Long> drop, boolean wholeDir)
            throws IOException, InterruptedException {
        String dir = appBackup() + "/" + ab.pkg;
        StringBuilder s = new StringBuilder();
        if (wholeDir) {
            s.append("rm -rf ").append(sq(dir)).append("\n");
            return Root.run(s.toString(), null, 60);
        }
        for (Long ts : drop) {
            // 同一条记录的 apk/data/user* 共用一个时间戳前缀，.part 残片也一并带走
            s.append("rm -f ").append(sq(dir)).append("/").append(ts).append("-*\n");
        }
        JSONObject rest = ab.prune(drop);
        if (rest != null) {
            File f = new File(ctx.getCacheDir(), "info.json");
            try (FileOutputStream os = new FileOutputStream(f)) {
                os.write(rest.toString().getBytes("UTF-8"));
            }
            s.append("cp ").append(sq(f.getAbsolutePath())).append(" ")
                    .append(sq(dir + "/!BackupInfo!" + ab.pkg + ".json")).append("\n");
        } else if (drop.size() >= ab.byTs.size()) {
            // 记录确实删空了才连索引、图标、空目录一起清；rmdir 留不住就随它，
            // 目录里可能还有别人的东西，不能因此把整个应用判成清理失败。
            s.append("rm -f ").append(sq(dir + "/!BackupInfo!" + ab.pkg + ".json")).append("\n")
                    .append("rm -f ").append(sq(dir + "/!icon!" + ab.pkg)).append("\n")
                    .append("rmdir ").append(sq(dir)).append(" 2>/dev/null; true\n");
        }
        // 索引本来就缺失或与归档对不上、但归档还有剩：不动索引与图标，
        // 列表那边按文件时间戳兜底照样能显示
        return Root.run(s.toString(), null, 60);
    }

    public static final class Summary {
        public final String pkg;
        public final long time;
        /** 备份时记录的应用名，应用已卸载时拿它当列表标题。 */
        public final String name;
        public final String versionName;
        public final long versionCode;
        /** 这个应用在备份目录里占用的磁盘字节数（所有记录相加）。 */
        public final long bytes;

        Summary(String pkg, long time, String name, String versionName, long versionCode,
                long bytes) {
            this.pkg = pkg;
            this.time = time;
            this.name = name;
            this.versionName = versionName;
            this.versionCode = versionCode;
            this.bytes = bytes;
        }

        String display(boolean withTime) {
            String top = versionName.isEmpty()
                    ? (versionCode > 0 ? Long.toString(versionCode) : "有备份")
                    : versionName;
            String day = new java.text.SimpleDateFormat("yyyy-MM-dd")
                    .format(new java.util.Date(time));
            // 行高有限，日期与占用并排一行
            String second = withTime
                    ? day + " · " + hb(bytes)
                    : hb(bytes);
            return bytes > 0 ? top + "\n" + second : (withTime ? top + "\n" + day : top);
        }
    }

    List<Record> listBackups(String pkg) {
        List<Record> out = new ArrayList<>();
        String dir = appBackup() + "/" + pkg;
        String json = Root.readText(dir + "/!BackupInfo!" + pkg + ".json");
        JSONObject o = null;
        try {
            o = new JSONObject(json);
        } catch (Exception e) {
            return out;
        }
        JSONArray arr = o.optJSONArray("backupList");
        if (arr == null) return out;
        Map<Long, Record> byTs = new HashMap<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject r = arr.optJSONObject(i);
            if (r == null) continue;
            long t = r.optLong("backupTime", 0);
            if (t <= 0 || byTs.containsKey(t)) continue;
            Record rec = new Record(t, r.optString("name", pkg),
                    r.optString("versionName", ""), r.optLong("versionCode", 0));
            byTs.put(t, rec);
            out.add(rec);
        }
        try {
            String script = "R=" + sq(dir) + "\n"
                    + "[ -d \"$R\" ] || exit 0\n"
                    + "stat -c '%s|%n' \"$R\"/* 2>/dev/null\n";
            Root.Result r = Root.run(script, null, 20);
            Set<Long> extra = new HashSet<>();
            for (String raw : r.out.split("\n")) {
                String line = raw.trim();
                int bar = line.indexOf('|');
                if (bar <= 0) continue;
                String name = line.substring(bar + 1);
                int slash = name.lastIndexOf('/');
                if (slash >= 0) name = name.substring(slash + 1);
                Matcher m = ARCHIVE.matcher(name);
                if (!m.matches()) continue;
                long ts;
                try {
                    ts = Long.parseLong(m.group(1));
                } catch (NumberFormatException e) {
                    continue;
                }
                Record rec = byTs.get(ts);
                if (rec == null) {
                    // BackupInfo 丢了但归档还在，按时间戳补一条只知文件的记录
                    if (!extra.add(ts)) continue;
                    rec = new Record(ts, pkg, "", 0);
                    byTs.put(ts, rec);
                    out.add(rec);
                }
                rec.files.put(m.group(2), name);
                try {
                    rec.bytesOf.put(m.group(2), Long.parseLong(line.substring(0, bar)));
                } catch (NumberFormatException ignored) {}
            }
        } catch (Exception ignored) {}
        for (int i = out.size() - 1; i >= 0; i--) {
            if (out.get(i).files.isEmpty()) out.remove(i);
        }
        java.util.Collections.sort(out, (a, b) -> Long.compare(b.time, a.time));
        return out;
    }

    // ---------- 备份 ----------

    /**
     * 请求停止：备份脚本在开头把 pid 写进 PID_FILE，这里连同它的直接子进程
     * （tar / 压缩器 / 进度探针）一起杀掉。半截 .part 不在这里删——
     * 下次重跑这个应用时脚本自己会先清掉。
     */
    void stop() {
        try {
            Root.run("P=$(cat " + PID_FILE + " 2>/dev/null)\n"
                    + "[ -n \"$P\" ] || exit 0\n"
                    + "for k in $(pgrep -P \"$P\" 2>/dev/null); do kill -9 \"$k\" 2>/dev/null; done\n"
                    + "kill -9 \"$P\" 2>/dev/null\n", null, 20);
        } catch (Exception ignored) {
            // 杀不掉也不该卡住界面：后台循环看到 cancel 标记一样会收手
        }
    }

    Root.Result backup(AppEntry e, int scope, Root.LineListener listener)
            throws IOException, InterruptedException {
        long ts = System.currentTimeMillis();
        Fmt f = fmt(prefs.format());
        File icon = prefs.backupIcon() ? renderIcon(e) : null;
        File info = writeInfo(e, ts);
        return Root.run(buildBackupScript(e, ts, f, partsOf(scope), icon, info), listener, 0);
    }

    /** 备份时把本工具的安装包复制到备份目录同级。 */
    Root.Result copySelf(Root.LineListener listener) throws IOException, InterruptedException {
        String src = ctx.getApplicationInfo().sourceDir;
        String dir = selfDir();
        String target = dir + "/" + selfApkName();
        StringBuilder s = new StringBuilder();
        s.append("mkdir -p ").append(sq(dir)).append(" || exit 1\n");
        s.append("cp -f ").append(sq(src)).append(' ').append(sq(target))
                .append(" || { echo \"[self] FAIL 复制安装包\"; exit 1; }\n");
        if (isMedia(dir)) {
            s.append("chown 1023:1023 ").append(sq(target)).append("\n");
            s.append("chmod 0660 ").append(sq(target)).append("\n");
            s.append("restorecon ").append(sq(target)).append(" 2>/dev/null\n");
        }
        s.append("echo \"[self] ").append(sq(target)).append("\"\n");
        return Root.run(s.toString(), listener, 60);
    }

    private String selfApkName() {
        String v = "1.0.0";
        try {
            String got = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0).versionName;
            if (got != null && !got.isEmpty()) v = got;
        } catch (PackageManager.NameNotFoundException ignored) {}
        return "backuptoolbox17-v" + v.replaceAll("[^A-Za-z0-9._-]", "_") + ".apk";
    }

    // ---------- 恢复 ----------

    Root.Result restore(String pkg, Record rec, int scope, Root.LineListener listener)
            throws IOException, InterruptedException {
        return Root.run(buildRestoreScript(pkg, rec, partsOf(scope)), listener, 0);
    }

    // ---------- 脚本拼装 ----------

    private String buildBackupScript(AppEntry e, long ts, Fmt f, String[] parts, File icon, File info) {
        String out = appBackup() + "/" + e.pkg;
        int lvl = f.maxLevel > 0 ? Prefs.clamp(prefs.level(), 1, f.maxLevel) : 1;
        StringBuilder s = new StringBuilder();
        s.append("set -o pipefail\n");
        s.append("echo $$ > ").append(PID_FILE).append("\n");
        s.append("Z=").append(zstdVar()).append("\n");
        s.append("P=").append(sq(e.pkg)).append("\n");
        s.append("OUT=").append(sq(out)).append("\n");
        s.append("TS=").append(ts).append("\n");
        s.append("EXT=").append(f.ext).append("\n");
        s.append("LVL=").append(lvl).append("\n");
        // 压缩封成函数，段与段之间只换文件名
        s.append("CMP() { ").append(f.compress).append("; }\n");
        // 归档复验看的是结构而不是 tar 的退出码：数据目录里的 socket/fifo 会让
        // toybox tar 抱怨「unknown file type」并返回 1，但归档本身是完整的；
        // 真正危险的是 tar 半路段错误留下的截断流——那种情况 tar -tf 一定报错，
        // 且成员数为 0（连目录项都没写进去），两条一起判才不误伤。
        s.append("VRF() { VC=$(").append(f.dec).append(" \"$1\" 2>/dev/null")
                .append(" | tar -tf - 2>/dev/null | wc -l); VR=$?;")
                .append(" [ $VR -eq 0 ] && [ $VC -gt 0 ]; }\n");
        s.append("mkdir -p \"$OUT\" || exit 1\n");
        // 上次被杀留下的半成品，重开这个包时先清掉
        s.append("rm -f \"$OUT\"/*.part 2>/dev/null\n");
        s.append("N=0\n");
        s.append("GOT=\n");
        appendWatchers(s, probeProc(f.ext));
        // 分母先全部报出来：设备上的 mksh 只有 32 位算术，字节数一律交给 Java 累加
        if (has(parts, "apk")) {
            s.append("A=$(ST");
            for (String n : e.apkNames) s.append(' ').append(sq(e.apkDir + "/" + n));
            s.append(" | tr '\\n' ' ')\n");
            s.append("echo \"[bk] SIZE apk $A\"\n");
        }
        if (has(parts, "data")) {
            sizeDir(s, "data", "/data/data/$P");
            sizeDir(s, "user_de", "/data/user_de/0/$P");
        }
        if (has(parts, "user")) {
            sizeDir(s, "user", "/data/media/0/Android/data/$P");
            sizeDir(s, "apk_obb", "/data/media/0/Android/obb/$P");
        }

        if (has(parts, "apk")) {
            s.append("echo \"[bk] apk\"\n");
            s.append("A=\"$OUT/$TS-apk").append(f.ext).append("\"\n");
            s.append(mark("bk", "打包安装包")).append("\n");
            s.append("WATCH ").append(probeProc(f.ext)).append(" '[bk]' apk\n");
            // APK 本身就是 zip，再拿 -9 压一遍只是白烧 CPU，体积几乎不变
            s.append("LVLF=$LVL; LVL=1\n");
            s.append("tar --selinux -c -C ").append(sq(e.apkDir));
            for (String n : e.apkNames) s.append(' ').append(sq(n));
            s.append(" | CMP > \"$A.part\"; TRC=$?\n");
            s.append("if [ \"$TRC\" = 139 ]; then rm -f \"$A.part\"; tar -c -C ")
                    .append(sq(e.apkDir));
            for (String n : e.apkNames) s.append(' ').append(sq(n));
            s.append(" | CMP > \"$A.part\"; TRC=$?; fi\n");
            s.append("LVL=$LVLF; UNWATCH; echo \"[bk] END apk\"\n");
            s.append("case $TRC in 0|1) VQ apk \"$A.part\"; N=1; GOT=\"$GOT apk\";;")
                    .append(" *) echo \"[bk] FAIL apk\"; rm -f \"$A.part\"; exit 1;; esac\n");
        }

        if (has(parts, "data")) {
            appendPart(s, "data", "/data/data", "内部数据");
            appendPart(s, "user_de", "/data/user_de/0", "DE 数据");
        }
        if (has(parts, "user")) {
            appendPart(s, "user", "/data/media/0/Android/data", "外部数据");
            appendPart(s, "apk_obb", "/data/media/0/Android/obb", "obb");
        }

        // 所选范围一个归档都没产出时不要写 BackupInfo，否则会留下空记录。
        s.append("[ \"$N\" -gt 0 ] || { echo \"[bk] EMPTY $P\"; exit 3; }\n");
        s.append(mark("bk", "复验归档")).append("\n");
        s.append("FIN\n");
        s.append(mark("bk", "写备份记录")).append("\n");
        if (icon != null) {
            s.append("cp ").append(sq(icon.getAbsolutePath())).append(" \"$OUT/!icon!$P\"\n");
        }
        s.append("cp ").append(sq(info.getAbsolutePath())).append(" \"$OUT/!BackupInfo!$P.json\"\n");
        if (isMedia(out)) s.append(ownerFix(out));
        s.append("echo \"[bk] DONE $P $TS$GOT ").append(f.ext).append("\"\n");
        return s.toString();
    }

    /**
     * 每段归档写完都复验一次：toybox tar 在 /data/data 下偶发段错误，
     * 静默留下半截归档比直接失败危险得多。
     */
    private void appendPart(StringBuilder s, String tag, String base, String label) {
        s.append("if [ -d ").append(sq(base)).append("/$P ]; then")
                .append(" echo \"[bk] ").append(tag).append("\";")
                .append(' ').append(mark("bk", label)).append(";")
                .append(" MK ").append(tag).append(' ').append(sq(base))
                // 目录看不见通常意味着命名空间或权限出了问题，不能当成「没有数据」静默略过
                .append(" else echo \"[bk] SKIP ").append(tag).append("（看不到 ")
                .append(base).append("/$P）\"; fi\n");
    }

    /**
     * 进度探针：每 1 秒读一次取样进程的 rchar，按「[bk] PROG 段名 字节」打一行。
     * 备份取压缩器的入流（未压缩字节，与 du 分母同量纲），
     * 恢复取解压器的入流（归档字节，与 stat 分母同量纲），
     * 两边都不会像 tar 那样把压缩耗时算成已完成。
     * 间隔取 1 秒是因为恢复一个段常常只有几秒，2 秒只能采到一两个点，速度永远算不出来。
     * 后台子进程必须 </dev/null：脚本本身从 stdin 灌进来，抢读会吃掉后面的命令。
     */
    private static void appendWatchers(StringBuilder s, String probe) {
        // mksh 不接受 echo "… $(f "x")" 这种嵌套引号，取数一律先落到变量再打印
        s.append("SZ() { R=$(du -sb \"$1\" 2>/dev/null | cut -f1); [ -n \"$R\" ] || R=0; echo \"$R\"; }\n");
        s.append("ST() { for p in \"$@\"; do R=$(stat -c %s \"$p\" 2>/dev/null);")
                .append(" [ -n \"$R\" ] || R=0; echo \"$R\"; done; }\n");
        s.append("SUB() { awk -v a=\"$1\" -v b=\"$2\" 'BEGIN { printf \"%.0f\\n\", a - b }'; }\n");
        s.append("SZD() { A=$(SZ \"$1\"); B=$(SZ \"$1/lib\"); SUB \"$A\" \"$B\"; }\n");
        s.append("SIZ() { V=$(SZD \"$2\"); echo \"[bk] SIZE $1 $V\"; }\n");
        s.append("SIF() { V=$(ST \"$2\"); echo \"[rs] SIZE $1 $V\"; }\n");
        s.append("WATCH() { ( N=$1; G=$2; T=$3; while :; do sleep 1;")
                .append(" P=$(pgrep -n \"$N\" 2>/dev/null || pidof \"$N\" 2>/dev/null); P=${P%% *};")
                .append(" [ -n \"$P\" ] || continue;")
                .append(" R=$(sed -n 's/^rchar: *\\([0-9]*\\).*/\\1/p' \"/proc/$P/io\" 2>/dev/null);")
                .append(" [ -n \"$R\" ] || continue; echo \"$G PROG $T $R\";")
                .append(" done ) < /dev/null & WPID=$!; }\n");
        s.append("UNWATCH() { [ -n \"$WPID\" ] && { kill \"$WPID\" 2>/dev/null;")
                .append(" wait \"$WPID\" 2>/dev/null; }; WPID=; }\n");
        // 复验推迟到全部段打包完之后并行做：几段同时解压校验，墙钟只按最慢的一段算，
        // 而不是逐段串行「打包→解压全量过一遍」。段的 END 在打包完时就发出去，
        // 界面上的段进度不用等复验。
        s.append("V_apk= V_data= V_user_de= V_user= V_apk_obb=\n");
        s.append("VQ() { VRF \"$2\" & eval \"V_$1=\\$!\"; }\n");
        // 一段打包：tar 被信号打死（如 toybox 偶发 SIGSEGV）会留下「成员数>0」的
        // 半截归档，光靠 VRF 判不出来，所以先看管道退出码：0/1（1 是 socket/fifo
        // 的抱怨）都算正常，SIGSEGV(139) 去掉 --selinux 重打一次，其它一律判失败。
        if (probe != null) {
            s.append("MK() { A=\"$OUT/$TS-$1$EXT\"; WATCH ").append(probe)
                    .append(" '[bk]' \"$1\";");
            s.append(" tar --selinux -c -C \"$2\" --exclude=\"$P/lib\" \"$P\" | CMP > \"$A.part\"; TRC=$?;");
            s.append(" if [ \"$TRC\" = 139 ]; then rm -f \"$A.part\";")
                    .append(" echo \"[bk] MARK 重试 $1（tar 段错误，不带 selinux）\";")
                    .append(" tar -c -C \"$2\" --exclude=\"$P/lib\" \"$P\" | CMP > \"$A.part\"; TRC=$?; fi;");
            s.append(" UNWATCH; echo \"[bk] END $1\";");
            s.append(" case $TRC in 0|1) VQ \"$1\" \"$A.part\"; N=1; GOT=\"$GOT $1\";;")
                    .append(" *) echo \"[bk] FAIL $1\"; rm -f \"$A.part\"; exit 1;; esac; }\n");
        }
        s.append("FIN() { for t in apk data user_de user apk_obb; do")
                .append(" eval \"q=\\$V_$t\"; [ -n \"$q\" ] || continue;")
                .append(" if wait \"$q\" && mv -f \"$OUT/$TS-$t$EXT.part\" \"$OUT/$TS-$t$EXT\"; then :;")
                .append(" else rm -f \"$OUT/$TS-$t$EXT.part\"; echo \"[bk] FAIL $t\"; exit 1; fi;")
                .append(" done; }\n");
    }

    /** 当前在做什么，直接进界面文案；比百分比更能解释进度条为什么停住。 */
    private static String mark(String tag, String label) {
        return "echo \"[" + tag + "] MARK " + label + "\"";
    }

    /**
     * 归档后缀对应的取样进程名。压缩器两侧读的都是「与分母同量纲」的字节：
     * 备份时它是未压缩入流（对上 du），恢复时它是归档本身（对上 stat）。
     * 不压缩的 .tar 没有压缩器，取 tar 自己的 rchar 等价。
     */
    private static String probeProc(String name) {
        String n = name.toLowerCase(Locale.US);
        if (n.endsWith(".zst") || n.endsWith(".zstd")) return "${Z##*/}";
        if (n.endsWith(".gz")) return "gzip";
        if (n.endsWith(".xz")) return "xz";
        if (n.endsWith(".lz4")) return "lz4";
        return "tar";
    }

    /** 备份分母：目录未压缩字节，扣掉 tar 排除的 lib。 */
    private void sizeDir(StringBuilder s, String tag, String dir) {
        s.append("SIZ ").append(tag).append(" \"").append(dir).append("\"\n");
    }

    private String buildRestoreScript(String pkg, Record rec, String[] parts) {
        String dir = appBackup() + "/" + pkg;
        StringBuilder s = new StringBuilder();
        s.append("set -o pipefail\n");
        s.append("echo $$ > ").append(PID_FILE).append("\n");
        s.append("Z=").append(zstdVar()).append("\n");
        s.append("P=").append(sq(pkg)).append("\n");
        s.append("SRC=").append(sq(dir)).append("\n");
        s.append("TS=").append(rec.time).append("\n");
        s.append("TMP=/data/local/tmp/btk17/$P\n");
        // 归档后缀跟着备份格式变，解包按文件自身后缀选压缩器
        s.append("UNP() { case \"$1\" in\n");
        s.append(" *.tar.zst) $Z -dc \"$1\";;\n");
        s.append(" *.tar.gz) gzip -dc \"$1\";;\n");
        s.append(" *.tar.xz) xz -dc \"$1\";;\n");
        s.append(" *.tar.lz4) lz4 -dc \"$1\";;\n");
        s.append(" *) cat \"$1\";;\n");
        s.append("esac; }\n");
        appendWatchers(s, null);

        String apkFile = rec.file("apk");
        // 恢复的分母就是归档自身大小，精确且几乎零成本；全部在动手前报完，
        // 界面按段名累加，中途不会改分母。
        sizeFile(s, "apk", apkFile);
        if (has(parts, "data")) {
            sizeFile(s, "data", rec.file("data"));
            sizeFile(s, "user_de", rec.file("user_de"));
        }
        if (has(parts, "user")) {
            sizeFile(s, "user", rec.file("user"));
            sizeFile(s, "apk_obb", rec.file("apk_obb"));
        }
        if (has(parts, "apk")) {
            if (apkFile == null) return s.append("echo \"[rs] FAIL 归档里没有 APK 段\"; exit 1\n")
                    .toString();
            s.append(installBlock(apkFile));
        } else {
            // 只还原数据：应用还在就直接落数据，不在则先装回归档里的 APK（否则没有 uid 与目录）。
            s.append("if [ -d /data/data/$P ]; then echo \"[rs] 跳过安装（范围不含 APK）\";")
                    .append(" echo \"[rs] END apk\";")
                    .append(" else ");
            if (apkFile == null) {
                s.append("echo \"[rs] FAIL 应用未安装且归档无 APK 段\"; exit 1; ");
            } else {
                s.append(installBlock(apkFile));
            }
            s.append("fi\n");
        }

        // 重装可能换 uid，后面所有属主/标签都以安装后的实际目录为准。
        s.append("NUID=$(stat -c %u /data/data/$P)\n");
        s.append("case \"$NUID\" in ''|*[!0-9]*) NUID=0;; esac\n");
        s.append("[ \"$NUID\" -gt 0 ] || { echo \"[rs] FAIL 取不到 uid\"; exit 1; }\n");

        if (has(parts, "data")) {
            appendRestoreData(s, "data", "/data/data", rec, "还原内部数据");
            appendRestoreData(s, "user_de", "/data/user_de/0", rec, "还原 DE 数据");
        }
        if (has(parts, "user")) {
            appendRestoreMedia(s, "user", "/data/media/0/Android/data", "$NUID:1078", rec, "还原外部数据");
            appendRestoreMedia(s, "apk_obb", "/data/media/0/Android/obb", "", rec, "还原 obb");
        }

        s.append("am force-stop \"$P\"\n");
        s.append("echo \"[rs] DONE $P ").append(String.join("+", parts)).append("\"\n");
        return s.toString();
    }

    /** 恢复分母：段对应的归档大小；归档缺失时为 0，与下面 if -f 的跳过分支一致。 */
    private void sizeFile(StringBuilder s, String tag, String file) {
        if (file == null) s.append("echo \"[rs] SIZE ").append(tag).append(" 0\"\n");
        else s.append("SIF ").append(tag).append(" \"$SRC/").append(file).append("\"\n");
    }

    private String installBlock(String apkFile) {
        boolean compat = prefs.compat();
        StringBuilder i = new StringBuilder();
        i.append("rm -rf \"$TMP\"; mkdir -p \"$TMP/apk\" || exit 1\n");
        i.append("echo \"[rs] 解出 APK\"\n");
        i.append(mark("rs", "解出安装包")).append("\n");
        i.append("WATCH ").append(probeProc(apkFile)).append(" '[rs]' apk\n");
        i.append("UNP \"$SRC/").append(apkFile)
                .append("\" | tar -x -C \"$TMP/apk\"")
                .append(" || { UNWATCH; echo \"[rs] FAIL apk\"; exit 1; }\n");
        i.append("UNWATCH; echo \"[rs] END apk\"\n");
        // pm 安装阶段没有可对账的字节流（写进会话由系统进程完成），只报阶段不报百分比
        i.append(mark("rs", "安装 APK")).append("\n");
        i.append("am force-stop \"$P\"\n");
        if (compat) {
            i.append("echo \"[rs] 兼容模式：整文件安装\"\n");
            i.append("PUB=/data/local/tmp/btk17_pub\n");
            i.append("rm -rf \"$PUB\"; mkdir -p \"$PUB\" || exit 1\n");
            i.append("cp \"$TMP/apk/\"*.apk \"$PUB/\" || { echo \"[rs] FAIL 复制到公共目录\"; exit 1; }\n");
            i.append("chmod 755 \"$PUB\"; chmod 644 \"$PUB\"/*.apk\n");
            i.append("for f in \"$PUB\"/*.apk; do R=$(pm install -r -t \"$f\" 2>&1);")
                    .append(" case \"$R\" in *Success*) echo \"[rs] $R\";;")
                    .append(" *) echo \"[rs] FAIL 安装 $f: $R\"; rm -rf \"$PUB\"; exit 1;; esac; done\n");
            i.append("rm -rf \"$PUB\"\n");
        } else {
            i.append("SID=$(pm install-create -r -t | tr -dc '0-9')\n");
            i.append("case \"$SID\" in ''|*[!0-9]*) SID=;; esac\n");
            i.append("[ -n \"$SID\" ] || { echo \"[rs] FAIL 无法创建安装会话\"; exit 1; }\n");
            i.append("cd \"$TMP/apk\" || { echo \"[rs] FAIL 解出的 APK 目录不见了\"; exit 1; }\n");
            i.append("ls *.apk >/dev/null 2>&1")
                    .append(" || { echo \"[rs] FAIL 归档里没有 .apk 文件\"; exit 1; }\n");
            i.append("for f in *.apk; do SZ=$(stat -c %s \"$f\");")
                    .append(" pm install-write -S \"$SZ\" \"$SID\" \"$f\" \"$PWD/$f\"")
                    .append(" || { echo \"[rs] FAIL 写入 $f\"; exit 1; }; done\n");
            i.append("R=$(pm install-commit \"$SID\" 2>&1); echo \"[rs] $R\"\n");
            i.append("case \"$R\" in *Success*|*success*) ;;")
                    .append(" *) echo \"[rs] FAIL 提交安装\"; exit 1;; esac\n");
        }
        i.append("cd /; rm -rf \"$TMP\"\n");
        return i.toString();
    }

    /**
     * /data/data 与 /data/user_de：安装后目录已带正确属主。
     * tar --selinux 还原的是备份当时的标签，重装换 uid 后类别就过期了；
     * restorecon 只有加 -D 才会按属主 uid 重算 per-app 类别（真机验证：
     * 同一探针目录 -RF 不动，-DRF 才从 s0 改成 s0:c512,c768）。
     */
    private void appendRestoreData(StringBuilder s, String tag, String base, Record rec,
                                   String label) {
        String file = rec.file(tag);
        if (file == null) {
            s.append("echo \"[rs] 跳过 ").append(tag).append("（归档没有这一段）\"\n");
            return;
        }
        s.append("if [ -f \"$SRC/").append(file).append("\" ]; then")
                .append(" echo \"[rs] ").append(tag).append("\";")
                .append(' ').append(mark("rs", label)).append(";")
                .append(" WATCH ").append(probeProc(file)).append(" '[rs]' ").append(tag).append(";")
                .append(" mkdir -p \"").append(base).append("/$P\";")
                .append(" OG=$(stat -c %g \"").append(base).append("/$P\");")
                .append(" CG=$(stat -c %g \"").append(base).append("/$P/cache\" 2>/dev/null);")
                .append(" [ -n \"$CG\" ] || CG=$((20000 + NUID - 10000));")
                .append(" find \"").append(base).append("/$P\" -mindepth 1 -maxdepth 1 -exec rm -rf {} +;")
                .append(" UNP \"$SRC/").append(file).append("\"")
                .append(" | tar --selinux -xp -C ").append(sq(base)).append(";")
                .append(" chown -R \"$NUID:$OG\" \"").append(base).append("/$P\";")
                .append(" for d in cache code_cache; do [ -e \"").append(base)
                .append("/$P/$d\" ] && chown \"$NUID:$CG\" \"").append(base).append("/$P/$d\"; done;")
                .append(" restorecon -DRF \"").append(base).append("/$P\" 2>/dev/null;")
                .append(" UNWATCH; echo \"[rs] END ").append(tag).append("\"; fi\n");
    }

    /**
     * /data/media 下两个目录：实测 /data/media/0/Android/data/&lt;pkg&gt; 属主是
     * uid:1078(ext_data_rw) 02770，obb 没有现存样例，所以先用同级目录探测，
     * 探测不到再退回调用方给的默认组（空则保持归档属主）。
     */
    private void appendRestoreMedia(StringBuilder s, String tag, String base,
                                   String fallbackGid, Record rec, String label) {
        String file = rec.file(tag);
        if (file == null) {
            s.append("echo \"[rs] 跳过 ").append(tag).append("（归档没有这一段）\"\n");
            return;
        }
        s.append("if [ -f \"$SRC/").append(file).append("\" ]; then")
                .append(" echo \"[rs] ").append(tag).append("\";")
                .append(' ').append(mark("rs", label)).append(";")
                .append(" WATCH ").append(probeProc(file)).append(" '[rs]' ").append(tag).append(";")
                .append(" OWN=;")
                .append(" for d in \"").append(base).append("\"/*; do")
                .append(" [ -d \"$d\" ] || continue;")
                .append(" U=$(stat -c %u \"$d\"); G=$(stat -c %g \"$d\");")
                .append(" if [ \"$U\" = 1023 ]; then OWN=1023:$G; else OWN=$NUID:$G; fi;")
                .append(" break; done;")
                .append(" [ -n \"$OWN\" ] || OWN=").append(fallbackGid).append(";")
                .append(" mkdir -p \"").append(base).append("/$P\";")
                .append(" find \"").append(base).append("/$P\" -mindepth 1 -maxdepth 1 -exec rm -rf {} +;")
                .append(" UNP \"$SRC/").append(file).append("\"")
                .append(" | tar --selinux -xp -C ").append(sq(base)).append(";")
                .append(" [ -n \"$OWN\" ] && chown -R \"$OWN\" \"").append(base).append("/$P\";")
                .append(" restorecon -RF \"").append(base).append("/$P\" 2>/dev/null;")
                .append(" UNWATCH; echo \"[rs] END ").append(tag).append("\"; fi\n");
    }

    private File renderIcon(AppEntry e) throws IOException {
        int size = 128;
        File f = new File(ctx.getCacheDir(), "icon.png");
        try {
            Drawable d = ctx.getPackageManager().getApplicationIcon(e.pkg);
            Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            d.setBounds(0, 0, size, size);
            d.draw(c);
            try (FileOutputStream os = new FileOutputStream(f)) {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, os);
            }
            bmp.recycle();
        } catch (Exception ex) {
            try (FileOutputStream os = new FileOutputStream(f)) {
                os.write(new byte[0]);
            }
        }
        return f;
    }

    /** 读取既有 BackupInfo 并追加本次记录，保持原版字段。 */
    private File writeInfo(AppEntry e, long ts) throws IOException {
        String dir = appBackup() + "/" + e.pkg;
        JSONObject info = null;
        try {
            info = new JSONObject(Root.readText(dir + "/!BackupInfo!" + e.pkg + ".json"));
        } catch (Exception ignored) {}
        if (info == null) info = new JSONObject();
        try {
            info.put("pkg", e.pkg);
            JSONArray list = info.optJSONArray("backupList");
            if (list == null) {
                list = new JSONArray();
                info.put("backupList", list);
            }
            JSONObject last = list.length() > 0 ? list.optJSONObject(list.length() - 1) : null;
            if (last != null && last.optLong("backupTime", -1) == ts) {
                last.put("backupTime2", ts);
            } else {
                JSONObject rec = new JSONObject();
                rec.put("backupTime", ts);
                rec.put("name", e.label);
                rec.put("versionCode", e.versionCode);
                rec.put("versionName", e.versionName);
                list.put(rec);
            }
        } catch (Exception ex) {
            throw new IOException("生成 BackupInfo 失败: " + ex);
        }
        File f = new File(ctx.getCacheDir(), "info.json");
        try (FileOutputStream os = new FileOutputStream(f)) {
            os.write(info.toString().getBytes("UTF-8"));
        }
        return f;
    }

    static String sq(String v) {
        return "'" + v.replace("'", "'\\''") + "'";
    }
}
