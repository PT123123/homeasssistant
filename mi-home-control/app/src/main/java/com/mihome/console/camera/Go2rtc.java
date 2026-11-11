package com.mihome.console.camera;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** 与内置 go2rtc 进程交互：配置生成、进程启动、登录/设备发现、取帧。 */
public final class Go2rtc {
    /** 与 Termux 上那套 1984/8554 错开，两套可以并存。 */
    public static final int API_PORT = 12984;
    public static final int RTSP_PORT = 19554;
    public static final String NAME = "livingroom";
    public static final String BASE = "http://127.0.0.1:" + API_PORT;
    public static final String STREAM_BASE = "rtsp://127.0.0.1:" + RTSP_PORT + "/" + NAME;
    /** 界面只显示探测线程刷新的快照，避免主线程发网络请求。 */
    public static volatile int lastConsumers = -1;

    private Go2rtc() {}

    public static File home(Context c) {
        File f = new File(c.getFilesDir(), "go2rtc");
        if (!f.exists()) f.mkdirs();
        return f;
    }

    public static File yamlFile(Context c) {
        return new File(home(c), "go2rtc.yaml");
    }

    public static File logFile(Context c) {
        return new File(home(c), "go2rtc.log");
    }

    public static String bin(Context c) {
        return new File(c.getApplicationInfo().nativeLibraryDir, "libgo2rtc.so")
                .getAbsolutePath();
    }

    /** 用单个 -c 配置启动，ConfigPath 才有值，登录成功后 PatchConfig 才能把 token 写回 yaml。 */
    public static String buildConfig(Context c) {
        String stream = CredStore.get(c, CredStore.STREAM, "");
        String uid = CredStore.get(c, CredStore.UID, "");
        String token = CredStore.get(c, CredStore.TOKEN, "");

        StringBuilder sb = new StringBuilder();
        sb.append("# 由 XiaomiCamera APK 自动生成，勿手工编辑\n");
        sb.append("api:\n");
        sb.append("  origin: \"*\"\n");
        sb.append("  listen: \"127.0.0.1:").append(API_PORT).append("\"\n");
        sb.append("rtsp:\n");
        sb.append("  listen: \"127.0.0.1:").append(RTSP_PORT).append("\"\n");
        sb.append("streams:\n");
        if (!stream.isEmpty()) {
            sb.append("  ").append(NAME).append(": \"")
                    .append(stream.replace("\"", "\\\"")).append("\"\n");
        } else {
            sb.append("  {}\n");
        }
        // 有 token 才写 xiaomi 段：启动时凭据就位，go2rtc 不会先缓存一个空 token 的 Cloud
        // （这正是 Termux 版 401 Unauthorized 的根因）。
        if (!uid.isEmpty() && !token.isEmpty()) {
            sb.append("xiaomi:\n");
            sb.append("  ").append(uid).append(": \"")
                    .append(token.replace("\"", "\\\"")).append("\"\n");
        }
        return sb.toString();
    }

    public static void writeConfig(Context c) throws Exception {
        home(c);
        try (FileOutputStream out = new FileOutputStream(yamlFile(c))) {
            out.write(buildConfig(c).getBytes(StandardCharsets.UTF_8));
        }
    }

    public static String readConfig(Context c) {
        try {
            return new String(java.nio.file.Files.readAllBytes(yamlFile(c).toPath()),
                    StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /** 从 go2rtc 写回的 yaml 里取出 xiaomi token（兼容 block 与 flow 两种写法）。 */
    public static String parseToken(String cfg) {
        if (cfg == null) return "";
        String[] lines = cfg.split("\\r?\\n");
        boolean in = false;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.startsWith("xiaomi:")) {
                String rest = line.substring("xiaomi:".length()).trim();
                if (rest.startsWith("{") && rest.endsWith("}")) {
                    return firstColonValue(rest.substring(1, rest.length() - 1));
                }
                in = true;
                continue;
            }
            if (in) {
                if (line.isEmpty()) continue;
                if (!raw.isEmpty() && (raw.charAt(0) == ' ' || raw.charAt(0) == '\t')) {
                    String v = firstColonValue(line);
                    if (!v.isEmpty()) return v;
                } else {
                    break;
                }
            }
        }
        return "";
    }

    private static String firstColonValue(String s) {
        int p = s.indexOf(':');
        if (p < 0) return "";
        String v = s.substring(p + 1).trim();
        if (v.length() >= 2 && ((v.startsWith("\"") && v.endsWith("\""))
                || (v.startsWith("'") && v.endsWith("'")))) {
            v = v.substring(1, v.length() - 1);
        }
        int comma = v.lastIndexOf(',');
        if (comma >= 0 && v.endsWith(",")) v = v.substring(0, comma).trim();
        return v;
    }

    public static Process start(Context c) throws Exception {
        writeConfig(c);
        ProcessBuilder pb = new ProcessBuilder(
                bin(c), "-c", yamlFile(c).getAbsolutePath());
        pb.directory(home(c));
        pb.environment().put("HOME", home(c).getAbsolutePath());
        pb.environment().put("TMPDIR", c.getCacheDir().getAbsolutePath());
        pb.redirectErrorStream(true);
        pb.redirectOutput(logFile(c));
        return pb.start();
    }

    public static final class Resp {
        public int code;
        public byte[] data = new byte[0];
        public String text() {
            return new String(data, StandardCharsets.UTF_8);
        }
        public boolean ok() { return code >= 200 && code < 300; }
    }

    private static Resp request(String url, String method, String form, int timeout)
            throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(timeout);
        conn.setReadTimeout(timeout);
        conn.setInstanceFollowRedirects(true);
        if (form != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type",
                    "application/x-www-form-urlencoded; charset=UTF-8");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(form.getBytes(StandardCharsets.UTF_8));
            }
        }
        Resp r = new Resp();
        try {
            r.code = conn.getResponseCode();
            InputStream in = r.code < 400 ? conn.getInputStream() : conn.getErrorStream();
            if (in != null) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] tmp = new byte[8192];
                int n;
                while ((n = in.read(tmp)) > 0) buf.write(tmp, 0, n);
                r.data = buf.toByteArray();
                in.close();
            }
        } finally {
            conn.disconnect();
        }
        return r;
    }

    public static Resp get(String path, int timeout) throws Exception {
        return request(BASE + path, "GET", null, timeout);
    }

    public static Resp postForm(String path, String form, int timeout) throws Exception {
        return request(BASE + path, "POST", form, timeout);
    }

    public static String form(String... kv) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (i > 0) sb.append('&');
            sb.append(URLEncoder.encode(kv[i], "UTF-8")).append('=')
                    .append(URLEncoder.encode(kv[i + 1], "UTF-8"));
        }
        return sb.toString();
    }

    public static boolean alive() {
        try {
            return get("/api/config", 800).ok();
        } catch (Exception e) {
            return false;
        }
    }

    /** GET /api/xiaomi：已登录的 userId 列表。 */
    public static List<String> users() {
        try {
            Resp r = get("/api/xiaomi", 2000);
            if (!r.ok()) return new ArrayList<>();
            JSONArray arr = new JSONArray(r.text());
            List<String> out = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) out.add(arr.getString(i));
            return out;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    /** GET /api/xiaomi?id=&region=：自动挑第一台摄像头，返回 xiaomi:// 流地址。 */
    public static String discoverCamera(String uid, String region) {
        try {
            String q = "/api/xiaomi?id=" + URLEncoder.encode(uid, "UTF-8")
                    + "&region=" + URLEncoder.encode(region, "UTF-8");
            Resp r = get(q, 12000);
            if (!r.ok()) return "";
            String body = r.text();
            JSONArray arr;
            if (body.trim().startsWith("{")) {
                JSONObject obj = new JSONObject(body);
                arr = obj.optJSONArray("sources");
                if (arr == null) return "";
            } else {
                arr = new JSONArray(body);
            }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.getJSONObject(i);
                String url = item.optString("url", "");
                if (url.startsWith("xiaomi://") && url.contains(".camera.")) {
                    if (!url.contains("subtype=")) url += "&subtype=sd";
                    return url;
                }
            }
            if (arr.length() > 0) {
                String url = arr.getJSONObject(0).optString("url", "");
                if (url.startsWith("xiaomi://")) {
                    if (!url.contains("subtype=")) url += "&subtype=sd";
                    return url;
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    /** 服务端直接给缩放后的 JPEG，机内不必解码全分辨率。 */
    public static byte[] frame() {
        try {
            Resp r = get("/api/frame.jpeg?src=" + NAME + "&w=160&h=90", 8000);
            if (r.ok() && r.data.length > 500) return r.data;
        } catch (Exception ignored) {
        }
        return null;
    }

    /** GET /api/streams：返回消费者数量，用于界面显示"是否真的出画面"。 */
    public static int consumers() {
        try {
            Resp r = get("/api/streams", 2000);
            if (!r.ok()) return -1;
            JSONObject obj = new JSONObject(r.text());
            JSONObject s = obj.optJSONObject(NAME);
            if (s == null) return -1;
            JSONArray cs = s.optJSONArray("consumers");
            return cs == null ? 0 : cs.length();
        } catch (Exception e) {
            return -1;
        }
    }
}
