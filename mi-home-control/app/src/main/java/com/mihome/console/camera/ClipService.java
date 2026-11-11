package com.mihome.console.camera;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.util.ArrayList;

/**
 * 存量录像分析前台服务，与实时采集服务 CameraService 完全隔离：
 * 不启动 go2rtc、不碰实时 Analyzer 线程、不影响实时服务的前台通知。
 * 应用退到后台也能跑完一批录像；进度由 ClipAnalyzer 的静态字段暴露给界面。
 */
public class ClipService extends Service {

    public static final String ACTION_ANALYZE = "com.mihome.console.camera.ANALYZE_CLIPS";
    public static final String ACTION_CANCEL = "com.mihome.console.camera.CANCEL_CLIPS";
    public static final String EXTRA_URIS = "clip_uris";
    public static final String EXTRA_TREE = "clip_tree";

    private static final String CHANNEL = "camera_clips";
    private static final int NOTIFY_ID = 2;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Thread worker;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            updateNotification();
            if (ClipAnalyzer.busy) {
                handler.postDelayed(this, 1200);
            } else {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "存量录像分析",
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("离线分析已有录像的进度");
        nm.createNotificationChannel(ch);
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_ANALYZE : intent.getAction();
        // 无论哪个 action 都必须先 startForeground：startForegroundService 启动后
        // 5 秒内不调用会抛 ForegroundServiceDidNotStartInTimeException（含「取消」时服务没在跑的情况）
        ensureForeground();
        if (ACTION_CANCEL.equals(action)) {
            ClipAnalyzer.cancel = true;
            updateNotification();
            if (!ClipAnalyzer.busy) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
            return START_NOT_STICKY;
        }
        // busy 但线程已死说明上一轮异常中断，允许重新提交，不要卡死
        if (ClipAnalyzer.busy && worker != null && worker.isAlive()) {
            updateNotification();
            return START_NOT_STICKY;
        }
        ArrayList<String> uris = intent != null ? intent.getStringArrayListExtra(EXTRA_URIS) : null;
        String tree = intent != null ? intent.getStringExtra(EXTRA_TREE) : null;
        if ((uris == null || uris.isEmpty()) && (tree == null || tree.isEmpty())) {
            ClipAnalyzer.summary = "没有选择任何录像文件";
            updateNotification();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        final ArrayList<String> list = uris == null ? new ArrayList<>() : uris;
        final String treeUri = tree;
        // 先占位，否则进度轮询可能在线程真正跑起来之前误判「已完成」而 stopSelf，
        // onDestroy 里的 cancel 就会把刚提交的任务掐掉。
        ClipAnalyzer.busy = true;
        worker = new Thread(() -> new ClipAnalyzer(this, list, treeUri).run(), "xc-clip-analyzer");
        worker.setDaemon(true);
        worker.start();
        handler.removeCallbacks(tick);
        handler.postDelayed(tick, 1200);
        return START_NOT_STICKY;
    }

    private void ensureForeground() {
        Notification n = buildNotification();
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFY_ID, n);
        }
    }

    private Notification buildNotification() {
        String text;
        if (ClipAnalyzer.busy) {
            text = "分析中 " + ClipAnalyzer.done + "/" + Math.max(1, ClipAnalyzer.total)
                    + " · " + ClipAnalyzer.frames + " 帧";
            if (!ClipAnalyzer.current.isEmpty()) text += " · " + ClipAnalyzer.current;
        } else if (!ClipAnalyzer.summary.isEmpty()) {
            text = ClipAnalyzer.summary;
        } else {
            text = "准备分析…";
        }
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("存量录像分析")
                .setContentText(text.length() > 120 ? text.substring(0, 120) : text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setOngoing(ClipAnalyzer.busy)
                .setOnlyAlertOnce(true)
                .build();
    }

    private void updateNotification() {
        ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE))
                .notify(NOTIFY_ID, buildNotification());
    }

    @Override public void onDestroy() {
        // 正常完成时线程已结束，别留下 cancel=true 影响下一轮提交
        if (worker != null && worker.isAlive()) ClipAnalyzer.cancel = true;
        handler.removeCallbacks(tick);
        if (worker != null) worker.interrupt();
        super.onDestroy();
    }
}
