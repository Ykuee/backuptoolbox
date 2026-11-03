package com.ykuee.backuptoolbox;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * 备份/恢复期间挂住的前台服务。
 * 息屏本身不会杀进程，但会让 CPU 进休眠、并触发 HyperOS 这类 ROM 的后台回收，
 * 正在跑 tar 的进程一旦被回收，半截归档就留在那儿了。
 * PARTIAL_WAKE_LOCK 保证 CPU 不睡，前台服务保证进程优先级不被降级。
 */
public final class BackupService extends Service {

    private static final String CHANNEL = "btk17_job";
    private static final int NOTE = 17;
    private static final String EXTRA_TEXT = "text";
    private static final String ACTION_STOP = "com.ykuee.backuptoolbox.action.STOP";

    private static volatile boolean running;

    private NotificationManager nm;
    private PowerManager.WakeLock lock;
    private boolean foregrounded;

    public static boolean isRunning() {
        return running;
    }

    /** 开工或刷新进度；服务已在跑时只更新通知文案。 */
    public static void progress(Context c, String text) {
        running = true;
        Intent i = new Intent(c, BackupService.class).putExtra(EXTRA_TEXT, text);
        try {
            c.startForegroundService(i);
        } catch (Exception ignored) {
            // 后台启动受限不该拖垮备份本身
        }
    }

    public static void finish(Context c) {
        running = false;
        try {
            c.startService(new Intent(c, BackupService.class).setAction(ACTION_STOP));
        } catch (Exception ignored) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(CHANNEL,
                getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "backuptoolbox:job");
        lock.setReferenceCounted(false);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        String text = intent == null ? "" : intent.getStringExtra(EXTRA_TEXT);
        if (!foregrounded) {
            startForeground(NOTE, build(text));
            foregrounded = true;
            if (!lock.isHeld()) lock.acquire();
        } else {
            nm.notify(NOTE, build(text));
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        foregrounded = false;
        stopForeground(STOP_FOREGROUND_REMOVE);
        if (lock != null && lock.isHeld()) lock.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification build(String text) {
        Intent open = new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setContentTitle(getString(R.string.app_name))
                .setContentIntent(pi)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .setOnlyAlertOnce(true);
        b.setContentText(text == null || text.isEmpty()
                ? getString(R.string.notif_default) : text);
        return b.build();
    }
}
