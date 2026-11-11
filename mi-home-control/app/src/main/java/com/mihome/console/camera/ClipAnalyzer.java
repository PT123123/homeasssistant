package com.mihome.console.camera;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 存量录像离线分析（对应 PC 版 folderwatch.py 的「路线 0」）。
 *
 * 与实时 Analyzer 的区别只在「帧从哪来、时间轴怎么算」：
 *  实时：go2rtc /api/frame.jpeg，2fps，事件的 start/end 取手机当前时间
 *  存量：MediaMetadataRetriever 按 sample_fps 从录像里抽帧，事件的 start/end
 *        取「录像文件还原出的起始时间 + 文件内偏移」
 * 检测参数（阈值 / 帧差 / 状态机 / 3x3 区域）与实时完全一致，事件 JSON 与
 * 日报 HTML 格式也一致，写入同一个 events_&lt;日期&gt;.json，所以同一天两种来源
 * 的事件会自然合并，实时那边下次 closeEvent 重渲染日报也不会把它们冲掉。
 *
 * 边界：
 *  * 源文件只读：全程只通过 ContentResolver 打开 Uri，不改/不移动/不删除
 *  * processed_clips.json 去重，重跑同一文件先撤掉它上次产生的事件
 *  * 历史录像事件不推送 HA（HA 是实时联动；PC 版补推历史走 ha_bridge.py）
 *  * 纯 Android SDK，MediaMetadataRetriever 抽帧，不需要解码库、不需要权限
 */
public final class ClipAnalyzer implements Runnable {

    // ---------------- 进度（供 ClipService 通知与 PageCamera 状态卡读取） ----------------
    public static volatile boolean busy = false;
    public static volatile boolean cancel = false;
    public static volatile int total = 0;
    public static volatile int done = 0;
    public static volatile int failed = 0;
    public static volatile long frames = 0;
    public static volatile long events = 0;
    public static volatile String current = "";
    public static volatile String error = "";
    public static volatile String summary = "";

    // ---------------- 与 Analyzer.java 保持一致的检测参数 ----------------
    private static final float THRESHOLD = 0.012f;
    private static final int DIFF_PIXEL = 28;
    private static final int START_FRAMES = 3;
    private static final int END_FRAMES = 10;
    private static final int SCALE_W = 160;
    private static final int SCALE_H = 90;

    private static final String[] REGION_NAMES =
            {"左上", "上", "右上", "左", "中", "右", "左下", "下", "右下"};
    private static final String[] EXTS = {".mp4", ".mkv", ".avi", ".mov", ".ts"};
    private static final long MIN_FILE_BYTES = 200 * 1024L;
    private static final int MAX_TREE_DEPTH = 6;
    private static final int MAX_TREE_FILES = 500;

    // 20261110_103000.mp4 / 2026-11-10 10-30-00.mp4
    private static final Pattern TS = Pattern.compile(
            "(?<!\\d)(20\\d{2})[-_.]?(\\d{2})[-_.]?(\\d{2})"
                    + "[-_.T ]?(\\d{2})[:._-]?(\\d{2})[:._-]?(\\d{2})(?!\\d)");
    // 按天分目录：.../2026-11-10/10/xxx.mp4
    private static final Pattern DATE = Pattern.compile(
            "(?<!\\d)(20\\d{2})[-_.]?(\\d{2})[-_.]?(\\d{2})(?!\\d)");
    private static final Pattern HOUR = Pattern.compile("[^0-9]{0,3}(\\d{1,2})(?=[^0-9]|$)");

    private static final String PREF = "camera_clips";
    private static final String KEY_FPS = "sample_fps";
    private static final String KEY_TREE = "last_tree";

    private final Context ctx;
    private final List<String> uriStrings;
    private final String treeString;

    /** 待分析文件（Uri + 元数据）。 */
    private static final class Clip {
        Uri uri;
        String name;
        long size;
        long modified;
        String key;
    }

    public ClipAnalyzer(Context ctx, List<String> uriStrings, String treeString) {
        this.ctx = ctx.getApplicationContext();
        this.uriStrings = uriStrings == null ? new ArrayList<>() : new ArrayList<>(uriStrings);
        this.treeString = treeString;
    }

    // ---------------- 配置 ----------------

    public static float sampleFps(Context c) {
        try {
            return c.getSharedPreferences(PREF, Context.MODE_PRIVATE).getFloat(KEY_FPS, 1.0f);
        } catch (Exception e) {
            return 1.0f;
        }
    }

    public static void setSampleFps(Context c, float fps) {
        float v = Math.max(0.25f, Math.min(4f, fps));
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putFloat(KEY_FPS, v).apply();
    }

    public static String lastTree(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_TREE, "");
    }

    public static void setLastTree(Context c, String uri) {
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY_TREE, uri).apply();
    }

    /** 已生成的日报日期（倒序），供界面选择查看历史某一天。 */
    public static List<String> reportDays(Context c) {
        List<String> out = new ArrayList<>();
        File dir = reportsDir(c);
        File[] fs = dir.listFiles();
        if (fs != null) {
            for (File f : fs) {
                String n = f.getName();
                if (n.startsWith("report_") && n.endsWith(".html")) {
                    out.add(n.substring(7, n.length() - 5));
                }
            }
        }
        Collections.sort(out, Collections.reverseOrder());
        return out;
    }

    public static File reportFile(Context c, String day) {
        return new File(reportsDir(c), "report_" + day + ".html");
    }

    public static File indexFile(Context c, String day) {
        return new File(reportsDir(c), "index_" + day + ".md");
    }

    private static File reportsDir(Context c) {
        File d = new File(c.getFilesDir(), "reports");
        d.mkdirs();
        return d;
    }

    private File eventsFile(String day) {
        return new File(reportsDir(ctx), "events_" + day + ".json");
    }

    private static File processedFile(Context c) {
        return new File(reportsDir(c), "processed_clips.json");
    }

    // ---------------- 主流程 ----------------

    @Override
    public void run() {
        busy = true;
        cancel = false;
        done = 0;
        failed = 0;
        frames = 0;
        events = 0;
        current = "正在扫描文件…";
        error = "";
        summary = "";
        try {
            List<Clip> clips = collect();
            total = clips.size();
            if (total == 0) {
                summary = "没有找到可分析的录像文件（支持 mp4/mkv/avi/mov/ts，且大于 200KB）";
                return;
            }
            // 重跑同一文件时先撤掉旧事件，避免日报里出现重复记录
            Set<String> keys = new HashSet<>();
            for (Clip c : clips) keys.add(c.key);
            removeOldEvents(keys);

            Map<String, JSONArray> pending = new HashMap<>();
            JSONObject processed = readProcessed();
            float fps = sampleFps(ctx);
            for (Clip c : clips) {
                if (cancel) {
                    summary = "已取消，已完成 " + done + " / " + total + " 个文件";
                    break;
                }
                current = c.name;
                try {
                    List<JSONObject> evs = analyze(c, fps);
                    for (JSONObject ev : evs) {
                        String day = ev.optString("day");
                        JSONArray arr = pending.get(day);
                        if (arr == null) {
                            arr = new JSONArray();
                            pending.put(day, arr);
                        }
                        arr.put(ev);
                    }
                    processed.put(c.key, new JSONObject()
                            .put("name", c.name)
                            .put("at", System.currentTimeMillis())
                            .put("events", evs.size()));
                    done++;
                } catch (Exception e) {
                    failed++;
                    done++;
                    String msg = c.name + "： " + e.getClass().getSimpleName()
                            + (e.getMessage() == null ? "" : " " + e.getMessage());
                    error = msg.length() > 180 ? msg.substring(0, 180) : msg;
                }
            }
            writeProcessed(processed);
            mergeAndRender(pending);
            events = countPending(pending);
            StringBuilder sb = new StringBuilder();
            sb.append("已完成 ").append(done).append(" / ").append(total)
                    .append(" 个文件 · ").append(frames).append(" 帧 · ")
                    .append(events).append(" 个事件");
            if (failed > 0) sb.append(" · ").append(failed).append(" 个失败");
            if (pending.isEmpty()) sb.append("（无新增事件）");
            else sb.append(" · 日报 ").append(String.join("、", sortedDays(pending)));
            summary = sb.toString();
        } catch (Exception e) {
            error = "存量分析异常: " + e.getClass().getSimpleName() + " " + e.getMessage();
            summary = "分析失败";
        } finally {
            current = "";
            busy = false;
        }
    }

    private List<String> sortedDays(Map<String, JSONArray> m) {
        List<String> d = new ArrayList<>(m.keySet());
        Collections.sort(d);
        return d;
    }

    private long countPending(Map<String, JSONArray> m) {
        long n = 0;
        for (JSONArray a : m.values()) n += a.length();
        return n;
    }

    // ---------------- 文件收集 ----------------

    private List<Clip> collect() throws Exception {
        List<Clip> out = new ArrayList<>();
        if (treeString != null && !treeString.isEmpty()) {
            expandTree(Uri.parse(treeString), "", 0, out);
        } else {
            for (String s : uriStrings) {
                Clip c = describe(Uri.parse(s), null, 0L, 0L);
                if (c != null && supported(c.name)) out.add(c);
            }
        }
        return out;
    }

    /** 纯 SDK 遍历 SAF 目录树（不依赖 androidx DocumentFile）。 */
    private void expandTree(Uri tree, String parentId, int depth, List<Clip> out) {
        if (depth > MAX_TREE_DEPTH || out.size() >= MAX_TREE_FILES || cancel) return;
        String docId = parentId.isEmpty() ? DocumentsContract.getTreeDocumentId(tree) : parentId;
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        String[] proj = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
        };
        Cursor cur = null;
        try {
            cur = ctx.getContentResolver().query(children, proj, null, null, null);
            if (cur == null) return;
            while (cur.moveToNext() && out.size() < MAX_TREE_FILES) {
                String id = cur.getString(0);
                String name = cur.getString(1);
                String mime = cur.getString(2);
                long size = cur.isNull(3) ? 0L : cur.getLong(3);
                long mtime = cur.isNull(4) ? System.currentTimeMillis() : cur.getLong(4);
                if (name == null || id == null) continue;
                if (mime != null && mime.equals(DocumentsContract.Document.MIME_TYPE_DIR)) {
                    expandTree(tree, id, depth + 1, out);
                } else if (supported(name) && size >= MIN_FILE_BYTES) {
                    Uri fileUri = DocumentsContract.buildDocumentUriUsingTree(tree, id);
                    Clip c = describe(fileUri, name, size, mtime);
                    if (c != null) out.add(c);
                }
            }
        } catch (Exception ignored) {
            // 单个子目录不可读不影响其它文件
        } finally {
            if (cur != null) {
                try { cur.close(); } catch (Exception ignored) { }
            }
        }
    }

    private Clip describe(Uri uri, String hintName, long hintSize, long hintMtime) {
        String name = hintName;
        long size = hintSize;
        long mtime = hintMtime;
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(uri, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int si = c.getColumnIndex(OpenableColumns.SIZE);
                if (ni >= 0 && !c.isNull(ni) && name == null) name = c.getString(ni);
                if (si >= 0 && !c.isNull(si) && size == 0L) size = c.getLong(si);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) {
                try { c.close(); } catch (Exception ignored) { }
            }
        }
        if (name == null) {
            String s = uri.toString();
            int slash = s.lastIndexOf('/');
            name = slash >= 0 ? s.substring(slash + 1) : s;
        }
        if (mtime <= 0L) mtime = System.currentTimeMillis();
        if (size <= 0L) {
            // 有些 SAF Provider 不返回 SIZE，退回文件描述符拿真实长度
            try (android.os.ParcelFileDescriptor pfd =
                         ctx.getContentResolver().openFileDescriptor(uri, "r")) {
                if (pfd != null) size = pfd.getStatSize();
            } catch (Exception ignored) {
            }
        }
        if (size < MIN_FILE_BYTES) return null;
        Clip clip = new Clip();
        clip.uri = uri;
        clip.name = name;
        clip.size = size;
        clip.modified = mtime;
        // key 只用 Uri + 大小：SAF Uri 稳定、内容变了大小基本会变。
        // 不能拼 mtime —— 多文件选择时拿不到真实 mtime，每次 key 都不同会让去重彻底失效。
        clip.key = uri.toString() + "|" + size;
        return clip;
    }

    private static boolean supported(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        for (String e : EXTS) if (n.endsWith(e)) return true;
        return false;
    }

    // ---------------- 单文件分析 ----------------

    private List<JSONObject> analyze(Clip clip, float fps) throws Exception {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        List<JSONObject> evs = new ArrayList<>();
        try {
            try {
                mmr.setDataSource(ctx, clip.uri);
            } catch (Exception e) {
                // 某些 content:// Provider 不接受 Context+Uri 重载，退回文件描述符
                android.os.ParcelFileDescriptor pfd =
                        ctx.getContentResolver().openFileDescriptor(clip.uri, "r");
                if (pfd == null) throw new java.io.IOException("打不开文件");
                try {
                    mmr.setDataSource(pfd.getFileDescriptor());
                } finally {
                    pfd.close();
                }
            }
            String dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            long durationMs;
            try {
                durationMs = dur == null ? 0L : Long.parseLong(dur.trim());
            } catch (NumberFormatException e) {
                durationMs = 0L;
            }
            if (durationMs < 1000L) throw new java.io.IOException("读不到时长，可能不是有效录像");

            long startMs = parseStartMs(clip, durationMs);
            long stepMs = Math.max(250L, Math.round(1000.0 / fps));
            long stepUs = stepMs * 1000L;
            long durationUs = durationMs * 1000L;

            int[] prev = null;
            int width = 0, height = 0;
            boolean inEvent = false;
            int activeFrames = 0, idleFrames = 0;
            long eventStartOffsetMs = 0L;
            float eventPeak = 0f;
            int[] eventCells = new int[9];
            int nullFrames = 0;

            for (long tUs = 0; tUs < durationUs && !cancel; tUs += stepUs) {
                Bitmap raw = null;
                Bitmap small = null;
                try {
                    // 优先精确到指定时间：关键帧模式在长 GOP 录像里会连续返回同一张图，
                    // 帧差恒为 0，运动就全被漏掉；只在精确取帧失败时才退回关键帧。
                    raw = mmr.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST);
                    if (raw == null) {
                        raw = mmr.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                    }
                    if (raw == null) {
                        nullFrames++;
                        if (nullFrames >= 8) break; // 该设备解不了这个编码，别空转
                        continue;
                    }
                    nullFrames = 0;
                    small = Bitmap.createScaledBitmap(raw, SCALE_W, SCALE_H, true);
                    width = small.getWidth();
                    height = small.getHeight();
                    int[] px = new int[width * height];
                    int[] gray = new int[width * height];
                    small.getPixels(px, 0, width, 0, 0, width, height);

                    long sum = 0L;
                    for (int i = 0; i < px.length; i++) {
                        int r = (px[i] >> 16) & 0xFF, g = (px[i] >> 8) & 0xFF, b = px[i] & 0xFF;
                        gray[i] = (r * 77 + g * 150 + b * 29) >> 8;
                        sum += gray[i];
                    }
                    int mean = (int) (sum / Math.max(1, px.length));
                    frames++;
                    if (prev == null || prev.length != gray.length) {
                        prev = gray;
                        continue;
                    }
                    long prevSum = 0L;
                    for (int v : prev) prevSum += v;
                    int prevMean = (int) (prevSum / Math.max(1, prev.length));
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
                    if (sceneChange || ratio > 0.45f) ratio = 0f;

                    long nowMs = startMs + tUs / 1000L;
                    if (ratio >= THRESHOLD) {
                        activeFrames++;
                        idleFrames = 0;
                        if (!inEvent && activeFrames >= START_FRAMES) {
                            inEvent = true;
                            eventStartOffsetMs = tUs / 1000L - (START_FRAMES - 1) * stepMs;
                            if (eventStartOffsetMs < 0L) eventStartOffsetMs = 0L;
                            eventPeak = ratio;
                            eventCells = cells.clone();
                        } else if (inEvent) {
                            eventPeak = Math.max(eventPeak, ratio);
                            for (int i = 0; i < 9; i++) eventCells[i] += cells[i];
                        }
                    } else {
                        idleFrames++;
                        activeFrames = 0;
                        long span = tUs / 1000L - eventStartOffsetMs;
                        if (inEvent && (idleFrames >= END_FRAMES || span > 600_000L)) {
                            evs.add(makeEvent(clip, startMs + eventStartOffsetMs,
                                    nowMs, eventPeak, eventCells, eventStartOffsetMs));
                            inEvent = false;
                            idleFrames = 0;
                            eventPeak = 0f;
                            eventCells = new int[9];
                        }
                    }
                } finally {
                    if (small != null && small != raw) small.recycle();
                    if (raw != null) raw.recycle();
                }
            }
            if (inEvent) {
                long endMs = startMs + durationMs;
                evs.add(makeEvent(clip, startMs + eventStartOffsetMs,
                        endMs, eventPeak, eventCells, eventStartOffsetMs));
            }
            return evs;
        } finally {
            try { mmr.release(); } catch (Exception ignored) { }
        }
    }

    private JSONObject makeEvent(Clip clip, long startMs, long endMs,
                                 float peak, int[] cells, long sourceSec) throws Exception {
        SimpleDateFormat hms = new SimpleDateFormat("HH:mm:ss", Locale.CHINA);
        SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA);
        JSONObject ev = new JSONObject();
        ev.put("start", hms.format(new Date(startMs)));
        ev.put("end", hms.format(new Date(endMs)));
        ev.put("seconds", Math.max(1, Math.round((endMs - startMs) / 1000.0)));
        ev.put("peak", Math.round(peak * 10000) / 10000.0);
        ev.put("region", regionName(cells));
        ev.put("label", "motion");
        ev.put("day", day.format(new Date(startMs)));
        ev.put("origin", "clip");
        ev.put("source", clip.name);
        ev.put("source_sec", sourceSec / 1000L);
        ev.put("clip_key", clip.key);
        return ev;
    }

    private static String regionName(int[] cells) {
        int best = 0;
        for (int i = 1; i < 9; i++) if (cells[i] > cells[best]) best = i;
        return REGION_NAMES[best];
    }

    /** 从文件名 / 目录名还原录像起始时间；解析不到时用 mtime 减去时长倒推。 */
    private static long parseStartMs(Clip clip, long durationMs) {
        // SAF Uri 里的路径常被编码成 %2F / %3A，先解码才能匹配到日期与小时目录
        String path = Uri.decode(clip.uri.toString()) + "/" + clip.name;
        Matcher ts = TS.matcher(path);
        Calendar cal = null;
        while (ts.find()) {
            try {
                cal = build(ts.group(1), ts.group(2), ts.group(3),
                        ts.group(4), ts.group(5), ts.group(6));
            } catch (Exception ignored) {
                cal = null;
            }
        }
        if (cal != null) return cal.getTimeInMillis();

        Matcher d = DATE.matcher(path);
        String dateTail = null;
        String y = null, mo = null, da = null;
        while (d.find()) {
            y = d.group(1);
            mo = d.group(2);
            da = d.group(3);
            dateTail = path.substring(d.end());
        }
        if (y != null) {
            int hour = 0;
            if (dateTail != null) {
                Matcher h = HOUR.matcher(dateTail);
                if (h.find()) {
                    try {
                        int v = Integer.parseInt(h.group(1));
                        if (v >= 0 && v <= 23) hour = v;
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            try {
                Calendar c2 = build(y, mo, da, String.valueOf(hour), "0", "0");
                if (c2 != null) return c2.getTimeInMillis();
            } catch (Exception ignored) {
            }
        }
        return clip.modified - durationMs;
    }

    private static Calendar build(String y, String mo, String da,
                                  String h, String mi, String s) {
        Calendar c = Calendar.getInstance(Locale.CHINA);
        c.setLenient(false);
        c.clear();
        c.set(Integer.parseInt(y), Integer.parseInt(mo) - 1, Integer.parseInt(da),
                Integer.parseInt(h), Integer.parseInt(mi), Integer.parseInt(s));
        c.getTimeInMillis(); // 触发非法日期校验
        return c;
    }

    // ---------------- 事件落盘 / 日报 / 索引 ----------------

    private void removeOldEvents(Set<String> keys) {
        File[] fs = reportsDir(ctx).listFiles();
        if (fs == null) return;
        Set<String> touched = new HashSet<>();
        for (File f : fs) {
            String n = f.getName();
            if (!n.startsWith("events_") || !n.endsWith(".json")) continue;
            try {
                JSONArray arr = readArray(f);
                JSONArray out = new JSONArray();
                boolean changed = false;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject e = arr.getJSONObject(i);
                    if (keys.contains(e.optString("clip_key", ""))) changed = true;
                    else out.put(e);
                }
                if (changed) {
                    write(f, out.toString());
                    touched.add(n.substring(7, n.length() - 5));
                }
            } catch (Exception ignored) {
            }
        }
        for (String day : touched) {
            try {
                renderReport(day, readArray(eventsFile(day)));
                renderIndex(day, readArray(eventsFile(day)));
            } catch (Exception ignored) {
            }
        }
    }

    private void mergeAndRender(Map<String, JSONArray> pending) {
        for (Map.Entry<String, JSONArray> en : pending.entrySet()) {
            String day = en.getKey();
            try {
                File f = eventsFile(day);
                JSONArray arr = readArray(f);
                JSONArray add = en.getValue();
                for (int i = 0; i < add.length(); i++) arr.put(add.getJSONObject(i));
                List<JSONObject> sorted = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) sorted.add(arr.getJSONObject(i));
                sorted.sort(Comparator.comparing(o -> o.optString("start", "")));
                JSONArray out = new JSONArray();
                for (JSONObject o : sorted) out.put(o);
                write(f, out.toString());
                renderReport(day, out);
                renderIndex(day, out);
                if (day.equals(today())) Analyzer.eventsToday = out.length();
            } catch (Exception e) {
                error = "写日报失败 " + day + ": " + e.getClass().getSimpleName();
            }
        }
    }

    private static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(new Date());
    }

    /** 与 Analyzer.writeReport 完全相同的模板，两种来源互相覆盖也不会丢样式。 */
    private void renderReport(String d, JSONArray eventsArr) throws Exception {
        StringBuilder rows = new StringBuilder();
        int[] hours = new int[24];
        for (int i = 0; i < eventsArr.length(); i++) {
            JSONObject e = eventsArr.getJSONObject(i);
            String st = e.optString("start", "");
            if (st.length() >= 2) {
                try {
                    int h = Integer.parseInt(st.substring(0, 2));
                    if (h >= 0 && h < 24) hours[h]++;
                } catch (NumberFormatException ignored) {
                }
            }
            rows.append("<tr><td>").append(i + 1).append("</td><td>")
                    .append(st).append("</td><td>").append(e.optString("end", ""))
                    .append("</td><td>").append(e.optInt("seconds", 0))
                    .append("s</td><td>").append(e.optString("region", ""))
                    .append("</td><td>").append(e.optDouble("peak", 0))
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
                + " · 共 " + eventsArr.length() + " 个事件 · 已处理 "
                + (Analyzer.frames + ClipAnalyzer.frames) + " 帧</div>"
                + "<div class='card'><table><tr><th>#</th><th>开始</th><th>结束</th><th>时长</th>"
                + "<th>区域</th><th>峰值</th><th>标签</th></tr>" + rows + "</table>"
                + (eventsArr.length() == 0 ? "<div class='note'>今天还没有检测到活动事件。</div>" : "")
                + "</div><div class='card'><b style='color:#93c5fd'>24 小时分布</b>" + bars
                + "</div><div class='note'>数据只保存在本应用私有目录，不上传。"
                + "账号凭据用 AndroidKeyStore 加密保存。</div></body></html>";
        write(new File(reportsDir(ctx), "report_" + d + ".html"), html);
    }

    /** 事件 ↔ 源文件 ↔ 文件内秒数，对应 PC 版 data/folderwatch/index_&lt;日期&gt;.md。 */
    private void renderIndex(String d, JSONArray arr) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("# 回看索引 ").append(d).append("\n\n")
                .append("时间按录像文件名还原；文件内秒数可直接在播放器里跳转。\n\n")
                .append("| 时间 | 时长 | 区域 | 峰值 | 来源 | 文件内秒 |\n")
                .append("|---|---|---|---|---|---|\n");
        int n = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject e = arr.getJSONObject(i);
            String src = e.optString("source", "");
            if (src.isEmpty()) continue;
            n++;
            sb.append("| ").append(e.optString("start", "")).append("–")
                    .append(e.optString("end", "")).append(" | ")
                    .append(e.optInt("seconds", 0)).append("s | ")
                    .append(e.optString("region", "")).append(" | ")
                    .append(e.optDouble("peak", 0)).append(" | ")
                    .append(src.replace("|", "\\|")).append(" | ")
                    .append(e.optLong("source_sec", 0)).append("s |\n");
        }
        if (n == 0) sb.append("\n（这一天还没有存量录像事件，实时事件不带来源文件。）\n");
        write(indexFile(ctx, d), sb.toString());
    }

    private JSONObject readProcessed() {
        try {
            File f = processedFile(ctx);
            if (f.exists()) {
                return new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()),
                        StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
        return new JSONObject();
    }

    private void writeProcessed(JSONObject o) {
        try {
            write(processedFile(ctx), o.toString());
        } catch (Exception ignored) {
        }
    }

    private static JSONArray readArray(File f) throws Exception {
        if (!f.exists()) return new JSONArray();
        String s = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        if (s.trim().isEmpty()) return new JSONArray();
        return new JSONArray(s);
    }

    private static void write(File f, String s) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
        }
    }
}
