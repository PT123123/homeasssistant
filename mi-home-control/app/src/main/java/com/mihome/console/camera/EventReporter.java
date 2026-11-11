package com.mihome.console.camera;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 可选的 Home Assistant 上报通道。
 *
 * <p>默认关闭（webhook 地址为空），此时分析器只在机内写事件与日报，不产生任何外部请求。
 * 用户在「摄像头」页填入 HA 集成创建的 webhook 地址后，每个运动事件结束时异步 POST 一次。
 * 上报失败只记日志、不影响本机采集；不重试堆积，避免离线时占用内存。
 */
public final class EventReporter {

    private static final String PREF = "camera_ha";
    private static final String KEY_URL = "ha_webhook";
    private static final String KEY_DEVICE = "ha_device";
    private static final String TAG = "CameraEventReporter";

    private EventReporter() { }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static String url(Context c) {
        return prefs(c).getString(KEY_URL, "");
    }

    public static String device(Context c) {
        String d = prefs(c).getString(KEY_DEVICE, "");
        return d.isEmpty() ? "livingroom" : d;
    }

    public static void configure(Context c, String webhook, String device) {
        prefs(c).edit()
                .putString(KEY_URL, webhook == null ? "" : webhook.trim())
                .putString(KEY_DEVICE, device == null ? "" : device.trim())
                .apply();
    }

    /** 由 Analyzer 在事件收尾时调用；立即返回，网络动作在后台线程完成。 */
    public static void push(Context c, JSONObject event) {
        final String endpoint = url(c);
        if (endpoint.isEmpty()) return;
        final String payload;
        try {
            payload = new JSONObject()
                    .put("type", "motion_event")
                    .put("device", device(c))
                    .put("event", event)
                    .toString();
        } catch (Exception e) {
            return;
        }
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(endpoint).openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(4000);
                conn.setReadTimeout(4000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(payload.getBytes(StandardCharsets.UTF_8));
                }
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    Log.w(TAG, "HA webhook 返回 " + code);
                }
            } catch (Exception e) {
                Log.w(TAG, "HA 上报跳过: " + e.getClass().getSimpleName());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "camera-ha-report").start();
    }
}
