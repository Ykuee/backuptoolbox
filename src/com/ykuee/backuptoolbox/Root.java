package com.ykuee.backuptoolbox;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * 以 su -c sh 执行脚本：脚本经 stdin 传入，规避参数长度与引号问题。
 *
 * KernelSU 会把 su 放在调用方的挂载命名空间里，而应用的命名空间中
 * /data/data 与 /data/user/0 是被遮住的空壳，[ -d /data/data/xxx ] 恒为假，
 * 于是内部数据段会被静默跳过。所以能进 init 命名空间时一律先 nsenter -t 1 -m。
 */
public final class Root {

    public interface LineListener {
        void onLine(String line);
    }

    private static boolean probed;
    private static boolean globalNs;

    private static synchronized String[] command() {
        if (!probed) {
            probed = true;
            try {
                Result r = exec(new String[] {"su", "-c", "nsenter -t 1 -m -- echo BTK_NS_OK"},
                        "", null, 15);
                globalNs = r.out.contains("BTK_NS_OK");
            } catch (Exception e) {
                globalNs = false;
            }
        }
        return globalNs
                ? new String[] {"su", "-c", "nsenter -t 1 -m -- sh"}
                : new String[] {"su", "-c", "sh"};
    }

    /** 是否成功切到了全局挂载命名空间，供界面提示。 */
    public static synchronized boolean usingGlobalNamespace() {
        return globalNs;
    }

    public static final class Result {
        public final int code;
        public final String out;
        public final String err;

        Result(int code, String out, String err) {
            this.code = code;
            this.out = out;
            this.err = err;
        }

        public boolean ok() {
            return code == 0;
        }
    }

    private Root() {}

    private static final class Sink {
        final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        final StringBuilder partial = new StringBuilder();
        final LineListener listener;

        Sink(LineListener listener) {
            this.listener = listener;
        }

        synchronized void write(byte[] data, int len) {
            buf.write(data, 0, len);
            if (listener == null) return;
            String s = new String(data, 0, len, StandardCharsets.UTF_8);
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '\n') {
                    listener.onLine(partial.toString());
                    partial.setLength(0);
                } else if (c != '\r') {
                    partial.append(c);
                }
            }
        }

        synchronized void finish() {
            if (listener != null && partial.length() > 0) {
                listener.onLine(partial.toString());
                partial.setLength(0);
            }
        }

        String text() {
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    public static Result run(String script, LineListener listener, int timeoutSec)
            throws IOException, InterruptedException {
        return exec(command(), script, listener, timeoutSec);
    }

    private static Result exec(String[] cmd, String script, LineListener listener, int timeoutSec)
            throws IOException, InterruptedException {
        Process p = new ProcessBuilder(cmd).start();
        Sink out = new Sink(listener);
        Sink err = new Sink(listener == null ? null : line -> listener.onLine("[err] " + line));
        Thread t1 = pump(p.getInputStream(), out);
        Thread t2 = pump(p.getErrorStream(), err);
        try (OutputStream os = p.getOutputStream()) {
            os.write(script.getBytes(StandardCharsets.UTF_8));
            os.flush();
        }
        boolean finished = timeoutSec > 0
                ? p.waitFor(timeoutSec, TimeUnit.SECONDS)
                : true;
        if (!finished) {
            p.destroy();
            p.waitFor(2, TimeUnit.SECONDS);
            t1.join(1000);
            t2.join(1000);
            return new Result(124, out.text(), "执行超时（>" + timeoutSec + "s），已终止。");
        }
        int code = p.waitFor();
        t1.join(3000);
        t2.join(3000);
        out.finish();
        err.finish();
        return new Result(code, out.text(), err.text());
    }

    public static String readText(String path) {
        try {
            Result r = run("cat '" + path + "' 2>/dev/null\n", null, 20);
            return r.ok() ? r.out : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static Thread pump(InputStream in, Sink sink) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[8192];
            try {
                int n;
                while ((n = in.read(buf)) > 0) sink.write(buf, n);
            } catch (IOException ignored) {
                // 进程退出时管道关闭属正常
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }
}
