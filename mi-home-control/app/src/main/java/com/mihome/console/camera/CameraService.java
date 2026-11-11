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

import java.util.List;

/** 前台服务：托管内置 go2rtc 进程 + 机内分析线程，凭据在启动时自动恢复。 */
public class CameraService extends Service {

    public static final String ACTION_START = "com.mihome.console.camera.START";
    public static final String ACTION_STOP = "com.mihome.console.camera.STOP";
    public static final String ACTION_RESTART = "com.mihome.console.camera.RESTART";

    public static volatile boolean running = false;
    public static volatile String state = "未启动";

    private static final String CHANNEL = "camera";
    private static final int NOTIFY_ID = 1;

    private Process proc;
    private Analyzer analyzer;
    private Thread analyzerThread;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            tick();
            handler.postDelayed(this, 15000);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "摄像头采集",
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("后台取流与本地分析状态");
        nm.createNotificationChannel(ch);
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopAll();
            return START_NOT_STICKY;
        }
        ensureForeground();
        if (ACTION_RESTART.equals(action)) {
            // 登录后配置变了（token / 新流），必须强制重载，并确保会话检查与分析线程都在
            running = true;
            new Thread(() -> {
                restartGo2rtc();
                boot();
            }, "xc-restart").start();
        } else if (!running) {
            running = true;
            new Thread(this::boot, "xc-boot").start();
        }
        return START_STICKY;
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
        String text = state + " · 帧 " + Analyzer.frames + " · 今日事件 " + Analyzer.eventsToday;
        if (!Analyzer.lastError.isEmpty() && !running) text = state + " · " + Analyzer.lastError;
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("小米摄像头分析")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }

    private void updateNotification() {
        ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE))
                .notify(NOTIFY_ID, buildNotification());
    }

    private void boot() {
        try {
            state = "启动内置 go2rtc…";
            if (!Go2rtc.alive()) restartGo2rtc();
            if (!waitAlive()) {
                state = "go2rtc 启动失败";
                updateNotification();
                return;
            }
            state = "恢复小米会话…";
            boolean streamChanged = ensureSession();
            if (streamChanged) {
                state = "加载摄像头流…";
                restartGo2rtc();
                waitAlive();
            }
            startAnalyzer();
            state = "运行中";
            handler.removeCallbacks(watchdog);
            handler.postDelayed(watchdog, 15000);
            updateNotification();
        } catch (Exception e) {
            state = "启动异常: " + e.getClass().getSimpleName();
            updateNotification();
        }
    }

    private boolean waitAlive() {
        for (int i = 0; i < 40; i++) {
            if (Go2rtc.alive()) return true;
            try { Thread.sleep(250); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** @return 是否发现并写入了新的摄像头流（需要重启 go2rtc 让流生效） */
    private boolean ensureSession() {
        List<String> users = Go2rtc.users();
        if (users.isEmpty()) {
            String u = CredStore.get(this, CredStore.USER, "");
            String p = CredStore.get(this, CredStore.PASS, "");
            if (!u.isEmpty() && !p.isEmpty()) {
                state = "用已保存的凭据自动登录…";
                try {
                    Go2rtc.postForm("/api/xiaomi",
                            Go2rtc.form("username", u, "password", p), 15000);
                } catch (Exception ignored) {
                }
                users = Go2rtc.users();
            }
        }
        if (users.isEmpty()) {
            state = "等待在应用内登录小米账号";
            return false;
        }
        String uid = users.get(0);
        CredStore.put(this, CredStore.UID, uid);
        harvestToken();
        if (CredStore.get(this, CredStore.STREAM, "").isEmpty()) {
            String region = CredStore.get(this, CredStore.REGION, "cn");
            String url = Go2rtc.discoverCamera(uid, region);
            if (!url.isEmpty()) {
                CredStore.put(this, CredStore.STREAM, url);
                CredStore.put(this, CredStore.DEVICE, url.replaceAll("\\?.*", ""));
                return true;
            }
            state = "已登录，但未找到摄像头设备";
        }
        return false;
    }

    /** 登录成功后 go2rtc 会把 token 写回 yaml，这里复制到加密存储，重启即可免登录。 */
    private void harvestToken() {
        String token = Go2rtc.parseToken(Go2rtc.readConfig(this));
        if (!token.isEmpty()) CredStore.put(this, CredStore.TOKEN, token);
    }

    private void startAnalyzer() {
        if (analyzerThread != null && analyzerThread.isAlive()) return;
        analyzer = new Analyzer(this);
        analyzerThread = new Thread(analyzer, "xc-analyzer");
        analyzerThread.start();
        Analyzer.ensureReport(this);
    }

    private synchronized void restartGo2rtc() {
        try {
            if (proc != null) {
                proc.destroy();
                try { proc.waitFor(); } catch (InterruptedException ignored) { }
            }
            Go2rtc.writeConfig(this);
            proc = Go2rtc.start(this);
        } catch (Exception e) {
            state = "go2rtc 启动失败: " + e.getMessage();
        }
    }

    private void tick() {
        harvestToken();
        if (!Go2rtc.alive() || proc == null || !proc.isAlive()) {
            restartGo2rtc();
        }
        if (running && (analyzerThread == null || !analyzerThread.isAlive())) {
            startAnalyzer();
        }
        updateNotification();
    }

    private void stopAll() {
        running = false;
        state = "已停止";
        handler.removeCallbacks(watchdog);
        if (analyzer != null) analyzer.stop();
        if (analyzerThread != null) analyzerThread.interrupt();
        if (proc != null) proc.destroy();
        proc = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override public void onDestroy() {
        running = false;
        handler.removeCallbacks(watchdog);
        if (analyzer != null) analyzer.stop();
        if (analyzerThread != null) analyzerThread.interrupt();
        if (proc != null) proc.destroy();
        super.onDestroy();
    }
}
