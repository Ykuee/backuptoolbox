package com.ykuee.backuptoolbox;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 备份/恢复任务的进度、日志与收尾文案，全部放在进程级单例里。
 *
 * 后台线程只认这个类、不认 Activity：主界面被销毁重建之后线程照旧在往这里写，
 * 回到界面 attach 上来就能接上同一条进度。反过来，把进度挂在 Activity 上会导致
 * 界面一关就再也看不到百分比，而且任务结束时的 setBusy(false) 打在旧实例上，
 * 新建的界面会一直停在「锁定」状态等一个永远不会来的回调。
 */
final class JobState {

    /** 界面观察者；回调一定跑在主线程。 */
    interface Listener {
        void onJob(Snapshot s);
    }

    /** 一次状态快照；finish 与 reload 是一次性的，取走即清。 */
    static final class Snapshot {
        boolean running;
        boolean reload;
        String head = "";
        String line = "";
        String finish;
        int bar;
    }

    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final List<String> TAGS = new ArrayList<>();
    private static final List<Long> SIZES = new ArrayList<>();
    private static final StringBuilder LOG = new StringBuilder();

    private static Context ctx;
    private static Listener listener;

    private static boolean running;
    private static boolean cancel;
    private static boolean needReload;
    private static String finishText;
    private static String head = "", phase = "", verb = "已处理";
    private static String line = "";
    private static int index, count, apps, bar;
    private static long done, total, bytes, startMs, refT, refD, uiMs, notifMs;

    private JobState() {}

    static void init(Context c) {
        ctx = c.getApplicationContext();
    }

    static boolean isRunning() {
        synchronized (LOCK) {
            return running;
        }
    }

    /** 用户点了停止：后台循环在应用之间看这个标记收手，正在打包的那个靠杀进程树中断。 */
    static void requestCancel() {
        synchronized (LOCK) {
            cancel = true;
        }
    }

    static boolean cancelled() {
        synchronized (LOCK) {
            return cancel;
        }
    }

    /**
     * 界面回来时接上任务。attach 当场回灌一次快照，
     * 所以熄屏再回来看到的不是「任务进行中」占位，而是跑到哪一步的真实进度。
     */
    static void attach(Listener l) {
        Snapshot s;
        Listener cb;
        synchronized (LOCK) {
            listener = l;
            s = consumeLocked();
            cb = l;
        }
        if (cb != null) cb.onJob(s);
    }

    static void detach(Listener l) {
        synchronized (LOCK) {
            if (listener == l) listener = null;
        }
    }

    private static void publish() {
        Snapshot s;
        Listener cb;
        synchronized (LOCK) {
            if (listener == null) return;   // 界面不在，状态留着等 onResume 接上
            s = consumeLocked();
            cb = listener;
        }
        MAIN.post(() -> cb.onJob(s));
    }

    private static Snapshot consumeLocked() {
        Snapshot s = new Snapshot();
        s.running = running;
        s.reload = needReload;
        s.head = head;
        s.line = line;
        s.bar = bar;
        s.finish = finishText;
        needReload = false;
        finishText = null;
        return s;
    }

    // ---------- 任务生命周期 ----------

    /** 一批任务开始；verb 是「已备份 / 已恢复」这类措辞。 */
    static void reset(int n, String v) {
        synchronized (LOCK) {
            running = true;
            cancel = false;
            needReload = false;
            finishText = null;
            count = n;
            verb = v;
            apps = 0;
            bytes = 0;
            startMs = SystemClock.elapsedRealtime();
            uiMs = 0;
            notifMs = 0;
        }
    }

    /** 本批里的下一个应用开始。 */
    static void begin(String h, int i) {
        synchronized (LOCK) {
            head = h;
            index = i;
            done = 0;
            total = 0;
            bar = 0;
            phase = "测量大小…";
            line = "";
            TAGS.clear();
            SIZES.clear();
            refT = 0;
            refD = 0;
            uiMs = 0;
            notifMs = 0;
        }
        // 每个应用一开口就先挂上通知：测量大小到第一个 PROG 之间有几秒空档，
        // 没有这条的话熄屏状态下看起来像停在这个应用上没动。
        if (ctx != null) BackupService.progress(ctx, h + "\n测量大小…");
        publish();
    }

    /** 不属于某个归档段的阶段，比如「复制 备份工具箱 安装包…」：推进度没意义，只换文案。 */
    static void mark(String text) {
        synchronized (LOCK) {
            phase = text;
            uiMs = 0;
            notifMs = 0;
        }
        tick();   // 走一遍渲染，顺带把通知文案刷成这个阶段的
    }

    /** 一个应用结束，把它的总量记下来推算后面还没开始的应用。 */
    static void finishApp() {
        synchronized (LOCK) {
            if (total > 0) {
                bytes += total;
                apps++;
            }
        }
    }

    /**
     * 一批任务结束。finish 是给人看的收尾文案，界面可能已经不在了，
     * 所以先存着，等下一个 attach 的人取走。
     */
    static void end(String finish, boolean reload) {
        synchronized (LOCK) {
            running = false;
            finishText = finish;
            needReload = reload;
        }
        if (ctx != null) BackupService.finish(ctx);
        publish();
    }

    // ---------- 进度协议 ----------

    /**
     * 脚本用四类行驱动界面：
     *   SIZE 段名 字节…   动手前把每段大小全部报完，构成分母
     *   PROG 段名 字节    探针每 1 秒报一次本段已处理字节
     *   END  段名         本段结束（极小的段跑不满一个采样周期，靠它推进度）
     *   MARK 文案         当前阶段名，解释进度条为什么 momentarily 不动
     * 设备上的 mksh 只有 32 位算术，所以字节累加一律放在这里做。
     * 这些行不进日志，否则一次长任务能刷出上千行。
     */
    static void onLine(String raw) {
        if (raw == null) return;
        String[] p = raw.split(" ");
        if (p.length >= 3 && ("[bk]".equals(p[0]) || "[rs]".equals(p[0]))) {
            if ("SIZE".equals(p[1])) {
                long sum = 0;
                for (int i = 3; i < p.length; i++) {
                    try {
                        sum += Long.parseLong(p[i]);
                    } catch (NumberFormatException ignored) {}
                }
                size(p[2], sum);
                return;
            }
            if ("PROG".equals(p[1])) {
                try {
                    prog(p[2], Long.parseLong(p[3]));
                } catch (Exception ignored) {}
                return;
            }
            if ("END".equals(p[1])) {
                partEnd(p[2]);
                return;
            }
            if ("MARK".equals(p[1])) {
                synchronized (LOCK) {
                    phase = raw.substring(p[0].length() + p[1].length() + 2).trim();
                    uiMs = 0;
                    refT = 0;
                    refD = done;
                }
                tick();
                return;
            }
            if ("DONE".equals(p[1])) snap();
        }
        log(raw);
    }

    private static void size(String tag, long b) {
        synchronized (LOCK) {
            if (TAGS.contains(tag)) return;
            TAGS.add(tag);
            SIZES.add(b);
            total += b;
        }
    }

    private static void prog(String tag, long b) {
        synchronized (LOCK) {
            int i = TAGS.indexOf(tag);
            if (i < 0) return;
            long part = SIZES.get(i);
            if (b > part) b = part;
            long d = baseLocked(i) + b;
            if (d <= done) return;
            done = d;
        }
        tick();
    }

    private static void partEnd(String tag) {
        synchronized (LOCK) {
            int i = TAGS.indexOf(tag);
            if (i < 0) return;
            long d = baseLocked(i) + SIZES.get(i);
            if (d <= done) return;
            done = d;
            // 下一段是另一个压缩进程，跨段的窗口会把「上一段已完成」当成刚跑出来的量
            refT = 0;
            refD = done;
        }
        tick();
    }

    private static void snap() {
        synchronized (LOCK) {
            if (total <= done) return;
            done = total;
        }
        tick();
    }

    /** 段 i 之前所有段的字节和，用于把「本段进度」换算成整个应用的累计进度。 */
    private static long baseLocked(int i) {
        long b = 0;
        for (int k = 0; k < i; k++) b += SIZES.get(k);
        return b;
    }

    private static void tick() {
        long now = SystemClock.elapsedRealtime();
        long rate = 0;
        // 取样窗口至少 2 秒：低于这个长度时一次调度抖动就能把速度算成 0
        synchronized (LOCK) {
            if (refT > 0 && now - refT >= 2000 && done >= refD) {
                rate = (done - refD) * 1000 / (now - refT);
            }
            if (refT == 0 || now - refT >= 6000 || done < refD) {
                refT = now;
                refD = done;
            }
            long remain = total > done ? total - done : 0;
            long appMs = rate > 0 ? remain * 1000 / rate : -1;
            long allMs = -1;
            if (rate > 0 && (count <= 1 || apps >= 1 || total > 0)) {
                // 第一个应用跑完前没有均值可用，先拿本应用的体量当前面的预估：
                // 批量任务从一开始就有「全部剩」，跑完一个后自动换成真实均值。
                long avg = apps > 0 ? bytes / apps : total;
                long rest = count > index ? avg * (count - index) : 0;
                allMs = (remain + rest) * 1000 / rate;
            }
            renderLocked(now, rate, appMs, allMs);
        }
        publish();
    }

    /** 调用方需持有 LOCK。 */
    private static void renderLocked(long now, long rate, long appMs, long allMs) {
        StringBuilder b = new StringBuilder();
        b.append(total > 0 ? (int) Math.min(100, done * 100 / total) + "%" : "大小未知");
        b.append(" · ").append(verb).append(' ')
                .append(BackupManager.hb(done)).append('/').append(BackupManager.hb(total));
        if (rate > 0) b.append(" · ").append(BackupManager.hb(rate)).append("/s");
        else b.append(" · 测速中");
        if (!phase.isEmpty()) b.append(" · ").append(phase);
        if (count > 1) b.append(" · 累计 ").append(BackupManager.hb(bytes + done));
        b.append(" · 已用 ").append(hms(Math.max(0, now - startMs)));
        if (count <= 1) {
            if (appMs >= 0) b.append(" · 还剩 ").append(hms(appMs));
        } else {
            if (appMs >= 0) b.append(" · 本应用剩 ").append(hms(appMs));
            if (allMs >= 0) b.append(" · 全部剩 ").append(hms(allMs));
        }
        line = b.toString();
        bar = total > 0 ? (int) Math.min(1000, done * 1000 / total) : 0;
        final String text = head + "\n" + line;
        if (now - uiMs >= 500) uiMs = now;
        if (now - notifMs >= 1500 && ctx != null) {
            notifMs = now;
            BackupService.progress(ctx, text);
        }
    }

    static String hms(long ms) {
        long s = Math.max(0, ms / 1000);
        if (s < 60) return s + " 秒";
        long m = s / 60;
        if (m < 60) return m + " 分 " + (s % 60) + " 秒";
        return m / 60 + " 小时 " + (m % 60) + " 分";
    }

    /** 距开始跑了多久，给收尾文案用。 */
    static long elapsedMs() {
        synchronized (LOCK) {
            return startMs == 0 ? 0 : SystemClock.elapsedRealtime() - startMs;
        }
    }

    /** 本批已完成应用的总量，备份收尾报的是这个（失败的应用不计入）。 */
    static long bytesSum() {
        synchronized (LOCK) {
            return bytes;
        }
    }

    /** 已处理字节，恢复只有一个应用时用它兜住 total 缺失的情况。 */
    static long doneBytes() {
        synchronized (LOCK) {
            return done;
        }
    }

    // ---------- 日志 ----------

    static void log(String l) {
        if (l == null) return;
        synchronized (LOCK) {
            LOG.append(l).append('\n');
            // 日志只保留尾部，避免长时间运行后内存无上限增长
            while (LOG.length() > 60000) {
                int cut = LOG.indexOf("\n", LOG.length() - 50000);
                if (cut < 0) break;
                LOG.delete(0, cut + 1);
            }
        }
        persist(l);
    }

    static String logText() {
        synchronized (LOCK) {
            return LOG.toString();
        }
    }

    static void clearLog() {
        synchronized (LOCK) {
            LOG.setLength(0);
        }
    }

    /** 同步落一份到 files/log/run.log，超过上限直接重开，保证有界。 */
    private static void persist(String l) {
        if (ctx == null) return;
        try {
            File dir = new File(ctx.getFilesDir(), "log");
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            File f = new File(dir, "run.log");
            if (f.length() > 200_000 && !f.delete()) return;
            try (FileOutputStream os = new FileOutputStream(f, true)) {
                String stamp = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
                        .format(new Date());
                os.write((stamp + " " + l + "\n").getBytes("UTF-8"));
            }
        } catch (Exception ignored) {
            // 日志写不下去不影响备份恢复本身
        }
    }
}
