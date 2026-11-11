package com.mihome.console.camera;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 机内轻量分析：2fps 拉单帧 -> 帧差/亮度突变抑制 -> 事件状态机 -> 3x3 区域
 * -> 事件 JSON + 深色 HTML 日报。纯 Android SDK，无 Termux、无电脑、无大模型。
 * 与 PC 版 pipeline.py 同构但为运动级简化版（不含光流/ORB/ONNX 检测）。
 */
public final class Analyzer implements Runnable {

    public static volatile long frames = 0;
    public static volatile long eventsToday = 0;
    public static volatile String lastError = "";
    public static volatile String lastFrameAt = "";

    private static final float THRESHOLD = 0.012f;
    private static final int DIFF_PIXEL = 28;
    private static final int START_FRAMES = 3;
    private static final int END_FRAMES = 10;

    private final Context ctx;
    private volatile boolean running = true;
    private int[] prev;
    private int width, height;
    private boolean inEvent = false;
    private int activeFrames, idleFrames;
    private long eventStartMs;
    private float eventPeak;
    private int[] eventCells = new int[9];
    private String today = "";

    public Analyzer(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        reportsDir().mkdirs();
        today = day(System.currentTimeMillis());
        try {
            File f = eventsFile(today);
            if (f.exists()) {
                eventsToday = new JSONArray(new String(
                        java.nio.file.Files.readAllBytes(f.toPath()),
                        StandardCharsets.UTF_8)).length();
            } else {
                eventsToday = 0;
            }
        } catch (Exception ignored) {
        }
    }

    public void stop() { running = false; }

    private File reportsDir() {
        return new File(ctx.getFilesDir(), "reports");
    }

    private String day(long ms) {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(new Date(ms));
    }

    private File eventsFile(String d) {
        return new File(reportsDir(), "events_" + d + ".json");
    }

    private File reportFile(String d) {
        return new File(reportsDir(), "report_" + d + ".html");
    }

    public static File todayReport(Context c) {
        String d = new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(new Date());
        return new File(new File(c.getFilesDir(), "reports"), "report_" + d + ".html");
    }

    @Override
    public void run() {
        while (running) {
            long t0 = System.currentTimeMillis();
            try {
                byte[] jpg = Go2rtc.frame();
                if (jpg == null) {
                    lastError = "取不到帧（摄像头流未连接或会话失效）";
                } else {
                    process(jpg);
                    frames++;
                    lastError = "";
                    lastFrameAt = new SimpleDateFormat("HH:mm:ss", Locale.CHINA)
                            .format(new Date());
                }
            } catch (Exception e) {
                lastError = "分析异常: " + e.getClass().getSimpleName();
            }
            long cost = System.currentTimeMillis() - t0;
            long wait = 500 - cost;
            if (wait > 0) {
                try { Thread.sleep(wait); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void process(byte[] jpg) {
        Bitmap bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
        if (bmp == null) return;
        width = bmp.getWidth();
        height = bmp.getHeight();
        int[] gray = new int[width * height];
        int[] px = new int[width * height];
        bmp.getPixels(px, 0, width, 0, 0, width, height);
        bmp.recycle();
        long sum = 0;
        for (int i = 0; i < px.length; i++) {
            int r = (px[i] >> 16) & 0xFF, g = (px[i] >> 8) & 0xFF, bl = px[i] & 0xFF;
            gray[i] = (r * 77 + g * 150 + bl * 29) >> 8;
            sum += gray[i];
        }
        int mean = (int) (sum / Math.max(1, px.length));
        if (prev == null || prev.length != gray.length) {
            prev = gray;
            return;
        }

        long prevSum = 0;
        for (int v : prev) prevSum += v;
        int prevMean = (int) (prevSum / Math.max(1, prev.length));
        // 开/关灯、红外切换这类整幅亮度跳变不算运动事件
        boolean sceneChange = Math.abs(mean - prevMean) > 25;

        int changed = 0;
        int[] cells = new int[9];
        for (int i = 0; i < gray.length; i++) {
            if (Math.abs(gray[i] - prev[i]) > DIFF_PIXEL) {
                changed++;
                int x = i % width, y = i / width;
                int cx = Math.min(2, x * 3 / Math.max(1, width));
                int cy = Math.min(2, y * 3 / Math.max(1, height));
                cells[cy * 3 + cx]++;
            }
        }
        prev = gray;
        float ratio = (float) changed / Math.max(1, gray.length);
        if (sceneChange || ratio > 0.45f) ratio = 0; // 云台转动/整屏切换抑制

        long now = System.currentTimeMillis();
        today = day(now);
        if (ratio >= THRESHOLD) {
            activeFrames++;
            idleFrames = 0;
            if (!inEvent && activeFrames >= START_FRAMES) {
                inEvent = true;
                eventStartMs = now - (START_FRAMES - 1) * 500L;
                eventPeak = ratio;
                eventCells = cells.clone();
            } else if (inEvent) {
                eventPeak = Math.max(eventPeak, ratio);
                for (int i = 0; i < 9; i++) eventCells[i] += cells[i];
            }
        } else {
            idleFrames++;
            activeFrames = 0;
            if (inEvent && (idleFrames >= END_FRAMES || now - eventStartMs > 600_000L)) {
                closeEvent(now);
            }
        }
    }

    private void closeEvent(long endMs) {
        inEvent = false;
        idleFrames = 0;
        activeFrames = 0;
        try {
            JSONArray arr;
            File f = eventsFile(today);
            if (f.exists()) {
                String s = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                        StandardCharsets.UTF_8);
                arr = new JSONArray(s);
            } else {
                arr = new JSONArray();
            }
            JSONObject ev = new JSONObject();
            SimpleDateFormat hms = new SimpleDateFormat("HH:mm:ss", Locale.CHINA);
            ev.put("start", hms.format(new Date(eventStartMs)));
            ev.put("end", hms.format(new Date(endMs)));
            ev.put("seconds", Math.round((endMs - eventStartMs) / 1000.0));
            ev.put("peak", Math.round(eventPeak * 10000) / 10000.0);
            ev.put("region", regionName(eventCells));
            ev.put("label", "motion");
            arr.put(ev);
            write(f, arr.toString());
            EventReporter.push(ctx, ev);
            eventsToday = arr.length();
            writeReport(today, arr);
        } catch (Exception e) {
            lastError = "写日报失败: " + e.getClass().getSimpleName();
        }
    }

    private static String regionName(int[] cells) {
        String[] names = {"左上", "上", "右上", "左", "中", "右", "左下", "下", "右下"};
        int best = 0;
        for (int i = 1; i < 9; i++) if (cells[i] > cells[best]) best = i;
        return names[best];
    }

    private void write(File f, String s) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
        }
    }

    private void writeReport(String d, JSONArray events) throws Exception {
        StringBuilder rows = new StringBuilder();
        int[] hours = new int[24];
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.getJSONObject(i);
            String st = e.optString("start", "");
            if (st.length() >= 2) {
                int h = Integer.parseInt(st.substring(0, 2));
                if (h >= 0 && h < 24) hours[h]++;
            }
            rows.append("<tr><td>").append(i + 1).append("</td><td>")
                    .append(st).append("</td><td>").append(e.optString("end", ""))
                    .append("</td><td>").append(e.optString("seconds", "0"))
                    .append("s</td><td>").append(e.optString("region", ""))
                    .append("</td><td>").append(e.optString("peak", ""))
                    .append("</td><td>").append(e.optString("label", "motion"))
                    .append("</td></tr>");
        }
        StringBuilder bars = new StringBuilder();
        for (int h = 0; h < 24; h++) {
            int pct = Math.min(100, hours[h] * 12);
            bars.append("<div class='bar'><span>").append(String.format(Locale.CHINA, "%02d", h))
                    .append("</span><i style='width:").append(pct).append("%'></i><b>")
                    .append(hours[h]).append("</b></div>");
        }
        String html = "<!doctype html><html lang='zh'><head><meta charset='utf-8'>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<title>活动日报 " + d + "</title><style>"
                + "body{background:#0f1115;color:#e5e7eb;font:14px/1.6 system-ui,sans-serif;"
                + "margin:0;padding:16px}h1{font-size:19px;color:#60a5fa;margin:0 0 4px}"
                + ".note{color:#94a3b8;font-size:12px;margin-bottom:16px}"
                + "table{width:100%;border-collapse:collapse;font-size:12px}"
                + "th,td{padding:6px 4px;border-bottom:1px solid #262b36;text-align:left}"
                + "th{color:#93c5fd;font-weight:600}.card{background:#171a21;border:1px solid #262b36;"
                + "border-radius:10px;padding:12px;margin-bottom:14px}"
                + ".bar{display:flex;align-items:center;gap:6px;font-size:11px;color:#94a3b8;height:15px}"
                + ".bar span{width:20px}.bar i{display:block;height:8px;background:#3b82f6;"
                + "border-radius:4px;min-width:2px}.bar b{font-weight:400}"
                + "</style></head><body><h1>活动日报 " + d + "</h1>"
                + "<div class='note'>本机 APK 直接分析 · 运动/事件级（无语义识别、无云端大模型）"
                + " · 共 " + events.length() + " 个事件 · 已处理 " + frames + " 帧</div>"
                + "<div class='card'><table><tr><th>#</th><th>开始</th><th>结束</th><th>时长</th>"
                + "<th>区域</th><th>峰值</th><th>标签</th></tr>" + rows + "</table>"
                + (events.length() == 0 ? "<div class='note'>今天还没有检测到活动事件。</div>" : "")
                + "</div><div class='card'><b style='color:#93c5fd'>24 小时分布</b>" + bars
                + "</div><div class='note'>数据只保存在本应用私有目录，不上传。"
                + "账号凭据用 AndroidKeyStore 加密保存。</div></body></html>";
        write(reportFile(d), html);
    }

    /** 界面首次打开时也要有一份空日报可看。 */
    public static void ensureReport(Context c) {
        File f = todayReport(c);
        if (f.exists()) return;
        try {
            new Analyzer(c).writeEmptyReport();
        } catch (Exception ignored) {
        }
    }

    private void writeEmptyReport() throws Exception {
        today = day(System.currentTimeMillis());
        writeReport(today, new JSONArray());
    }
}
