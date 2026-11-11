// xiaomicamera-cpp 入口
//   --source <file|rtsp://...>   单源分析（实时或单个录像）
//   --folder-once                扫一遍存量录像目录
//   --folder-watch               常驻轮询存量录像目录
//   --selftest                   纯逻辑自检，不需要 ffmpeg
#include <algorithm>
#include <chrono>
#include <cmath>
#include <csignal>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <iostream>
#include <string>
#include <thread>
#include <vector>

#ifdef _WIN32
#include <windows.h>
#endif

#include "agentio.h"
#include "analysis.h"
#include "analyzer.h"
#include "console.h"
#include "framesource.h"
#include "ha_upload.h"
#include "scene.h"
#include "store.h"
#include "util.h"
#include "webserver.h"

using namespace xc;

#ifdef _WIN32
#define XC_POPEN _popen
#define XC_PCLOSE _pclose
#define XC_DEVNULL "2>NUL"
#else
#define XC_POPEN popen
#define XC_PCLOSE pclose
#define XC_DEVNULL "2>/dev/null"
#endif

static std::string num_str(double v);

static void usage() {
    std::cout
        << "xiaomicamera-cpp 0.1.0  (C++17, zero third-party libs)\n"
        << "\n"
        << "  --config <file>     config.toml (default: ./config.toml)\n"
        << "  --out <dir>         data/ + reports/ root (default: ./out)\n"
        << "  --source <s>        file path or rtsp:// URL\n"
        << "  --folder-once       one pass over [folder] dir\n"
        << "  --folder-watch      poll [folder] dir forever\n"
        << "  --dir <dir>         override [folder] dir\n"
        << "  --jobs <n>          parallel workers for folder scan (0=auto, cap 4)\n"
        << "  --fast-scan         decode keyframes only (fast bulk scan, event edges +/-1 GOP)\n"
        << "  --force             re-analyze files already in processed.json\n"
        << "  --dry-run           list candidates only, do not analyze\n"
        << "  --max-seconds <n>   stop realtime source after N seconds\n"
        << "  --fps <n>           override sample fps\n"
        << "  --width <n>         analysis width (height = width*9/16)\n"
        << "  --preset <p>        fast | balanced | fine (speed/detail tier, default from\n"
        << "                      [preset] name, else balanced; explicit flags win)\n"
        << "  --ffmpeg <path>     ffmpeg executable (default: ffmpeg)\n"
        << "  --report-week <n>   write a weekly report over the last n days\n"
        << "  --report-scenes     rebuild scene timeline -> reports/scenes.html\n"
        << "  --export            write agent bundle -> out/agent/latest.json\n"
        << "  --from/--to <date>  bundle range YYYY-MM-DD (optional)\n"
        << "  --task <file.json>  run a xc-task/1.0 job (see AGENT_IO.md)\n"
        << "  --extract-clips     cut event clips (ffmpeg) for events with a source file\n"
        << "  --ha-url <url>      HA webhook URL (e.g. http://ha:8123/api/webhook/<ID>)\n"
        << "  --ha-device <name>  device id sent to HA (default: [camera] name)\n"
        << "  --ha-push           enable HA upload (can also set [ha] enabled=true)\n"
        << "  --ha-dry-run        print payload instead of POSTing\n"
        << "  --console           start the local web console (browser dashboard)\n"
        << "  --port <n>          console port (default: auto from 7788)\n"
        << "  --selftest          run built-in assertions\n"
        << "  --help              this text\n";
}

volatile sig_atomic_t g_console_stop = 0;

// 多线程 worker 并行时保护 stdout（事件行 / 进度行不串行截断）
static std::mutex g_log_mtx;
// 异步 HA 上报的未完成计数：退出前 drain，保证事件都发完
static std::atomic<int> g_ha_pending{0};

static std::string quote(const std::string& s) { return "\"" + s + "\""; }

// Windows 的 _popen -> cmd.exe /c：整条命令若以引号开头，cmd 会把它当成「带引号的程序名」，
// 导致参数解析错乱。这里整体再包一层引号（与 framesource.cpp 一致），让 cmd 按正常规则解析。
static std::string xc_popen_cmd(const std::string& inner) {
#ifdef _WIN32
    return "\"" + inner + "\"";
#else
    return inner;
#endif
}

static double probe_duration(const std::string& ffprobe, const std::string& file) {
    std::string cmd = quote(ffprobe) +
        " -v error -show_entries format=duration -of csv=p=0 " + quote(file) + " " XC_DEVNULL;
    FILE* p = XC_POPEN(xc_popen_cmd(cmd).c_str(), "r");
    if (!p) return 0;
    char buf[128] = {0};
    if (!std::fgets(buf, sizeof(buf), p)) { XC_PCLOSE(p); return 0; }
    XC_PCLOSE(p);
    double v = std::atof(buf);
    return (v > 0 && v < 1e7) ? v : 0;
}

// 公共版本（agentio.cpp 的任务模式用）：mtime - 时长倒推录像起点
double xc::probe_media_duration(const AppOptions& a, const std::string& file) {
    return probe_duration(a.ffprobe, file);
}

static AnalyzerOptions make_analyzer_options(const AppOptions& a, double fps) {
    AnalyzerOptions o;
    o.fps = fps;
    o.min_area_ratio = a.cfg.num("motion", "min_area_ratio", 0.005);
    o.min_duration_sec = a.cfg.num("motion", "min_duration_sec", 1.5);
    o.idle_timeout_sec = a.cfg.num("motion", "idle_timeout_sec", 6.0);
    o.global_motion_reject = a.cfg.boolean("motion", "global_motion_reject", true);
    o.global_motion_ratio = a.cfg.num("motion", "global_motion_ratio", 0.55);
    o.centroid_every = a.cfg.integer("motion", "centroid_every", 4);
    o.include_roi = a.cfg.rects("analysis", "include_roi");
    o.exclude_roi = a.cfg.rects("analysis", "exclude_roi");
    return o;
}

static FrameSource::Options make_source_options(const AppOptions& a, double fps,
                                                int width, const std::string& input,
                                                double start_epoch) {
    FrameSource::Options s;
    s.input = input;
    s.ffmpeg = a.ffmpeg;
    s.fps = fps;
    s.width = width;
    s.height = std::max(1, static_cast<int>(std::round(width * 9.0 / 16.0)));
    s.start_epoch = start_epoch;
    s.realtime = starts_with(lower(input), "rtsp://");
    s.keyframes_only = a.fast_scan && !s.realtime;  // 快扫只对文件生效
    return s;
}

// 把用户请求的并行数收敛到安全范围：0/负数 = 自动（核数一半，上限 8），硬上限 16。// 每个 worker 各带一个 ffmpeg 子进程；本机（22 核）实测 jobs=12 略优于 4（115 vs 108×），
// NAS/慢盘 I/O 受限时更多并行收益更大，故自动上限放到 8。
std::string xc::normalize_preset(const std::string& name) {
    std::string n = lower(trim(name));
    if (n == "fast" || n == "极速" || n == "speed") return "fast";
    if (n == "fine" || n == "精细" || n == "detail" || n == "detailed") return "fine";
    return "balanced";  // 含空串与未知名
}

// 按档位改写选项。CLI 显式给过的 --fps/--width/--fast-scan 永远优先。
// 通过改写 cfg 原始键生效（make_*_options 统一从 cfg 读），不侵入各 option 结构。
void xc::apply_preset(AppOptions& a, const std::string& name) {
    if (name.empty()) return;
    std::string p = normalize_preset(name);
    a.preset = p;
    if (p == "fast") {
        if (!a.fast_scan_explicit) a.fast_scan = true;
        if (!a.fps_explicit && a.fps_override <= 0) a.fps_override = 1;
        if (!a.width_explicit && a.width_override <= 0) a.width_override = 160;
        a.cfg.raw["folder"]["sample_fps"] = "1";
        a.cfg.raw["scene"]["window_sec"] = "20";
    } else if (p == "fine") {
        if (!a.fast_scan_explicit) a.fast_scan = false;
        if (!a.fps_explicit && a.fps_override <= 0) a.fps_override = 2;
        if (!a.width_explicit && a.width_override <= 0) a.width_override = 320;
        a.cfg.raw["folder"]["sample_fps"] = "2";
        a.cfg.raw["scene"]["window_sec"] = "5";
        a.cfg.raw["scene"]["match_corr"] = "0.78";
        a.cfg.raw["motion"]["centroid_every"] = "2";
    }
    // balanced：完全按 config.toml，不动任何值
}

int xc::clamp_jobs(int requested) {
    unsigned hw = std::thread::hardware_concurrency();
    int auto_jobs = hw > 0 ? static_cast<int>(hw / 2) : 2;
    if (auto_jobs < 1) auto_jobs = 1;
    if (auto_jobs > 8) auto_jobs = 8;
    int n = requested > 0 ? requested : auto_jobs;
    if (n < 1) n = 1;
    if (n > 16) n = 16;
    return n;
}

// 前向声明：HA 上报（定义见下方）
static void push_ha(const AppOptions& a, const MotionEvent& ev);

// 分析一路源，返回产生的事件数。
// scenes 非空且 [scene] enabled 时，逐帧喂 SceneWatcher 做时序场景分段。
int xc::analyze_stream(const AppOptions& a, EventStore& store, const std::string& input,
                   double start_epoch, bool realtime, double fps, int width,
                   std::vector<std::string>& touched_days,
                   std::function<void(const MotionEvent&)> on_event,
                   std::atomic<bool>* stop, double* video_sec_out,
                   SceneStore* scenes) {
    FrameSource src;
    if (!src.open(make_source_options(a, fps, width, input, start_epoch))) {
        std::cerr << "[xc] cannot open source: " << input << "\n";
        return 0;
    }
    Analyzer analyzer(make_analyzer_options(a, fps));
    analyzer.set_source(realtime ? "" : input);
    analyzer.reset_background();

    SceneOptions scene_opt = make_scene_options(a.cfg);
    SceneWatcher watcher(scene_opt, realtime ? "" : input);
    // 文件重跑先撤旧分段（实时流不动：重连产生的分段由重建阶段按相关性合并）
    if (scenes && scene_opt.enabled && !realtime) scenes->remove_source(realtime ? "" : input);

    int count = 0;
    double deadline = a.max_seconds > 0 ? now_epoch() + a.max_seconds : 0;
    Frame f;
    while (src.next(f)) {
        if (stop && stop->load()) break;
        SceneSegment seg;
        if (watcher.push(f, seg) && scenes) scenes->append(seg);
        MotionEvent ev;
        if (analyzer.push(f, ev)) {
            store.append(ev);
            touched_days.push_back(fmt_day(ev.start));
            ++count;
            {
                std::lock_guard<std::mutex> lk(g_log_mtx);
                std::cout << "[event] " << fmt_hms(ev.start) << "-" << fmt_hms(ev.end)
                          << " " << num_str(ev.duration()) << "s zone=" << ev.zone() << "\n";
            }
            push_ha(a, ev);
            if (on_event) on_event(ev);
        }
        if (deadline > 0 && now_epoch() >= deadline) break;
    }
    MotionEvent tail;
    if (analyzer.finish(tail)) {
        store.append(tail);
        touched_days.push_back(fmt_day(tail.start));
        ++count;
        push_ha(a, tail);
        if (on_event) on_event(tail);
    }
    SceneSegment last_seg;
    if (watcher.finish(last_seg) && scenes) scenes->append(last_seg);
    src.close();
    if (video_sec_out)
        *video_sec_out = static_cast<double>(src.frames_read()) / std::max(0.01, fps);
    return count;
}

// HA 上报（若启用）。失败仅记录，不影响分析主流程。
// 网络请求放到独立线程：实时/并行模式下不能让一次 POST 卡住读帧循环。
// dry-run 仍同步打印。cfg 与 payload 都按值拷进线程，避免生命周期竞争。
static void push_ha(const AppOptions& a, const MotionEvent& ev) {
    if (!a.ha.enabled || a.ha.url.empty()) return;
    std::string body = ha_payload(a.ha.device, ev);
    if (a.ha_dry_run) {
        std::lock_guard<std::mutex> lk(g_log_mtx);
        std::cout << "[ha-dry] " << body << "\n";
        return;
    }
    HaConfig cfg = a.ha;
    g_ha_pending.fetch_add(1);
    std::thread([cfg, body]() {
        bool ok = ha_push_json(cfg.url, body);
        {
            std::lock_guard<std::mutex> lk(g_log_mtx);
            std::cout << "[ha] " << (ok ? "ok" : "FAIL") << " -> " << cfg.url << "\n";
        }
        g_ha_pending.fetch_sub(1);
    }).detach();
}

// 退出前等异步 HA 上报全部完成（最长 ~10s，避免进程结束掐断网络线程）
static void wait_ha_drain() {
    for (int i = 0; i < 200 && g_ha_pending.load() > 0; ++i)
        std::this_thread::sleep_for(std::chrono::milliseconds(50));
}

// 用 ffmpeg 把源录像中某段切出来；best-effort：先流拷贝，失败再重编码。
static void extract_clip(const AppOptions& a, const std::string& out_dir,
                         const Json& ev) {
    const Json* src = ev.get("source");
    if (!src || src->as_string().empty()) return;  // 实时流无源文件可切
    double offset = 0, dur = 0;
    if (const Json* o = ev.get("clip_offset_sec")) offset = o->as_num(0);
    if (const Json* d = ev.get("duration_sec")) dur = d->as_num(0);
    if (dur <= 0) return;
    std::string day = ev.get("date") ? ev.get("date")->as_string() : fmt_day(now_epoch());
    std::string start = ev.get("start_hms") ? ev.get("start_hms")->as_string() : "00-00-00";
    for (char& c : start) if (c == ':') c = '-';
    std::string path = join_path(out_dir, day + "_" + start + ".mp4");
    make_dirs(out_dir);
    std::string cmd = quote(a.ffmpeg) +
        " -y -ss " + num_str(offset) + " -i " + quote(src->as_string()) +
        " -t " + num_str(dur) + " -c copy " + quote(path) + " " XC_DEVNULL;
    FILE* p = XC_POPEN(xc_popen_cmd(cmd).c_str(), "r");
    int rc = p ? XC_PCLOSE(p) : -1;
    if (rc != 0) {
        // 流拷贝失败（如关键帧不在边界）→ 重编码
        std::string cmd2 = quote(a.ffmpeg) +
            " -y -ss " + num_str(offset) + " -i " + quote(src->as_string()) +
            " -t " + num_str(dur) + " -c:v libx264 -c:a aac " + quote(path) + " " XC_DEVNULL;
        FILE* p2 = XC_POPEN(xc_popen_cmd(cmd2).c_str(), "r");
        if (p2) XC_PCLOSE(p2);
    }
    if (is_file(path)) std::cout << "[clip] " << path << "\n";
    else std::cerr << "[clip] 切片段失败：" << src->as_string() << "\n";
}

static std::string num_str(double v) {
    char b[32];
    std::snprintf(b, sizeof(b), "%.1f", v);
    return b;
}

// ---------------- 自检 ----------------
static int run_selftest() {
    int pass = 0, fail = 0;
    auto chk = [&](bool ok, const std::string& name) {
        if (ok) { ++pass; std::cout << "PASS " << name << "\n"; }
        else { ++fail; std::cout << "FAIL " << name << "\n"; }
    };

    // 1) 录像时间还原
    double t = 0;
    chk(parse_path_time("/sd/20261110_103000.mp4", 0, t) && fmt_hms(t) == "10:30:00",
        "parse full timestamp from filename");
    chk(parse_path_time("/sd/2026-11-10/14/clip.mp4", 0, t) && fmt_hms(t) == "14:00:00",
        "parse date + hour directory");
    chk(parse_path_time("/sd/2026-11-10 10-30-00.mp4", 0, t) && fmt_day(t) == "2026-11-10",
        "parse spaced timestamp");
    chk(!parse_path_time("/sd/clip_final.mp4", 0, t), "unparseable name returns false");

    // 2) 极简 JSON 往返
    Json j = parse_json("{\"a\":1.5,\"b\":\"中下\",\"c\":[1,2],\"d\":{\"e\":true}}");
    chk(j.get("a") && std::fabs(j.get("a")->as_num() - 1.5) < 1e-9, "json number");
    chk(j.get("b") && j.get("b")->as_string() == "中下", "json utf-8 string");
    chk(j.get("c") && j.get("c")->arr.size() == 2, "json array");
    chk(j.get("d") && j.get("d")->get("e") && j.get("d")->get("e")->b, "json nested bool");
    chk(json_escape("a\"b\n") == "a\\\"b\\n", "json escape");

    // 3) 3x3 区域命名
    chk(Analyzer::zone_name(2, 1) == "中下" && Analyzer::zone_name(0, 2) == "右上",
        "3x3 zone names");

    // 4) 事件状态机：连续运动 -> 一个事件
    {
        AnalyzerOptions o;
        o.fps = 2.0;
        o.min_duration_sec = 1.0;
        o.idle_timeout_sec = 2.0;
        o.min_area_ratio = 0.01;
        o.global_motion_ratio = 0.55;
        Analyzer an(o);
        const int W = 16, H = 9;
        auto frame = [&](int phase, double epoch) {
            Frame f;
            f.width = W; f.height = H; f.epoch = epoch; f.offset_sec = epoch;
            f.gray.assign(W * H, 0);
            if (phase > 0) {
                int v = (phase % 2) ? 200 : 40;
                for (int y = 3; y < 7; ++y)
                    for (int x = 6; x < 11; ++x) f.gray[y * W + x] = static_cast<uint8_t>(v);
            }
            return f;
        };
        int events = 0;
        MotionEvent last;
        for (int i = 0; i < 30; ++i) {
            MotionEvent ev;
            if (an.push(frame(i < 9 ? i : 0, 1000.0 + i * 0.5), ev)) { ++events; last = ev; }
        }
        MotionEvent tail;
        if (an.finish(tail)) { ++events; last = tail; }
        chk(events == 1, "state machine emits exactly one event");
        chk(last.samples >= 4, "state machine samples >= 4");
        chk(last.duration() >= 1.5, "state machine duration >= 1.5s");
        chk(!last.zone().empty() && last.zone() != "未知", "state machine computes a zone");
        chk(last.peak >= o.min_area_ratio, "state machine records peak");
    }

    // 5) 亮度突变整帧抑制
    {
        AnalyzerOptions o;
        o.fps = 2.0; o.min_duration_sec = 0.5; o.idle_timeout_sec = 1.0;
        o.bright_jump = 25;
        Analyzer an(o);
        int events = 0;
        for (int i = 0; i < 20; ++i) {
            Frame f; f.width = 16; f.height = 9; f.epoch = 2000.0 + i * 0.5;
            f.offset_sec = i * 0.5;
            f.gray.assign(16 * 9, static_cast<uint8_t>((i % 2) ? 0 : 200));
            MotionEvent ev;
            if (an.push(f, ev)) ++events;
        }
        chk(events == 0, "brightness jump frames are suppressed");
    }

    // 6) 全画面变化（云台转动）抑制
    {
        AnalyzerOptions o;
        o.fps = 2.0; o.min_duration_sec = 0.5; o.idle_timeout_sec = 1.0;
        o.bright_jump = 1000;  // 关掉亮度抑制，单独测全局抑制
        o.global_motion_reject = true; o.global_motion_ratio = 0.55;
        o.diff_threshold = 18;
        Analyzer an(o);
        int events = 0;
        for (int i = 0; i < 20; ++i) {
            Frame f; f.width = 16; f.height = 9; f.epoch = 3000.0 + i * 0.5;
            f.offset_sec = i * 0.5;
            f.gray.assign(16 * 9, static_cast<uint8_t>((i % 2) ? 0 : 60));
            MotionEvent ev;
            if (an.push(f, ev)) ++events;
        }
        chk(events == 0, "global-motion frames are rejected");
    }

    // 7) 事件落盘 / 撤销 / 日报 / 去重
    {
        StoreOptions so;
        so.out_dir = "out/_selftest";
        EventStore store(so);
        MotionEvent ev;
        ev.start = make_epoch(TimeParts{2026, 11, 10, 18, 16, 38});
        ev.end = ev.start + 3.0;
        ev.samples = 6; ev.motion_sum = 0.12; ev.peak = 0.04;
        ev.zones["中下"] = 6;
        ev.source = "/clips/a.mp4";
        ev.clip_offset_start = 12.0;
        store.append(ev);
        auto rows = store.load_day("2026-11-10");
        chk(rows.size() == 1, "event jsonl round trip");
        chk(!rows.empty() && rows[0].get("zone") &&
            rows[0].get("zone")->as_string() == "中下", "event zone field");
        store.write_report("2026-11-10");
        store.write_index("2026-11-10");
        std::string html;
        chk(read_text("out/_selftest/reports/report_2026-11-10.html", html) &&
            html.find("活动日报") != std::string::npos, "html report generated");
        std::string idx;
        chk(read_text("out/_selftest/reports/index_2026-11-10.md", idx) &&
            idx.find("a.mp4") != std::string::npos, "rewatch index generated");
        auto touched = store.remove_source("/clips/a.mp4");
        chk(store.load_day("2026-11-10").empty() && touched.size() == 1,
            "remove_source withdraws old events");
        store.mark("/clips/a.mp4", 12345, 678, "/clips/a.mp4", 1);
        store.flush_state();
        EventStore store2(so);
        chk(store2.already("/clips/a.mp4", 12345, 678), "processed.json persists across restarts");
        chk(!store2.already("/clips/a.mp4", 12346, 678), "signature change invalidates dedup");
    }

    // 8) HA webhook：URL 解析 + payload 构造
    {
        std::string host, path; int port = 0; bool secure = false;
        chk(ha_parse_url("http://192.168.1.10:8123/api/webhook/abc123", host, port, path, secure) &&
            host == "192.168.1.10" && port == 8123 && path == "/api/webhook/abc123" && !secure,
            "parse http url host/port/path");
        chk(ha_parse_url("https://ha.local/api/webhook/x", host, port, path, secure) &&
            port == 443 && path == "/api/webhook/x" && secure,
            "parse https url default port + secure flag");
        chk(!ha_parse_url("not-a-url", host, port, path, secure), "reject malformed url");

        MotionEvent ev;
        ev.start = make_epoch(TimeParts{2026, 11, 10, 10, 30, 3});
        ev.end = make_epoch(TimeParts{2026, 11, 10, 10, 30, 8});
        ev.peak = 0.0421;
        ev.zones["中下"] = 5;
        ev.source = "/c/clips/x.mp4";
        ev.clip_offset_start = 12.0;
        std::string p = ha_payload("livingroom", ev);
        chk(p.find("\"type\":\"motion_event\"") != std::string::npos, "payload has type");
        chk(p.find("\"device\":\"livingroom\"") != std::string::npos, "payload has device");
        chk(p.find("\"start\":\"10:30:03\"") != std::string::npos, "payload start hms");
        chk(p.find("\"end\":\"10:30:08\"") != std::string::npos, "payload end hms");
        chk(p.find("\"seconds\":5") != std::string::npos, "payload seconds (rounded)");
        chk(p.find("\"region\":\"中下\"") != std::string::npos, "payload region");
        chk(p.find("\"peak\":0.0421") != std::string::npos, "payload peak 4dp");
    }

    // 9) 并行数收敛：0/负数自动、下限 1、硬上限 16
    chk(clamp_jobs(0) >= 1 && clamp_jobs(0) <= 8, "clamp_jobs auto within [1,8]");
    chk(clamp_jobs(-5) == clamp_jobs(0) && clamp_jobs(1) == 1, "clamp_jobs negative=auto, min 1");
    chk(clamp_jobs(999) == 16, "clamp_jobs caps at 16");

    // 10) ROI 掩码路径：exclude 盖住运动方块 -> 无事件
    {
        AnalyzerOptions o;
        o.fps = 2.0; o.min_duration_sec = 1.0; o.idle_timeout_sec = 2.0;
        o.min_area_ratio = 0.01;
        o.bright_jump = 1000;  // 关掉亮度抑制，单独测 ROI（掩码内均值摆动会被放大误触发）
        // 运动方块在 x∈[6,11) y∈[3,7)，即 nx∈[0.375,0.69) ny∈[0.33,0.78)
        o.exclude_roi = {{0.35, 0.30, 0.70, 0.80}};
        Analyzer an(o);
        int events = 0;
        for (int i = 0; i < 30; ++i) {
            Frame f;
            f.width = 16; f.height = 9; f.epoch = 1000.0 + i * 0.5; f.offset_sec = i * 0.5;
            f.gray.assign(16 * 9, 0);
            if (i < 9) {
                int v = (i % 2) ? 200 : 40;
                for (int y = 3; y < 7; ++y)
                    for (int x = 6; x < 11; ++x) f.gray[y * 16 + x] = static_cast<uint8_t>(v);
            }
            MotionEvent ev;
            if (an.push(f, ev)) ++events;
        }
        chk(events == 0, "exclude_roi masks out the moving region");
    }

    // 11) ROI 掩码路径：include 只盖住方块 -> 照常出事件（正向对照，证明掩码没把运动误杀）
    {
        AnalyzerOptions o;
        o.fps = 2.0; o.min_duration_sec = 1.0; o.idle_timeout_sec = 2.0;
        o.min_area_ratio = 0.01;
        o.bright_jump = 1000;            // 同上：只测 ROI
        o.global_motion_reject = false;  // include 区域小，会把占比顶满触发全局抑制
        o.include_roi = {{0.35, 0.30, 0.70, 0.80}};
        Analyzer an(o);
        int events = 0;
        for (int i = 0; i < 30; ++i) {
            Frame f;
            f.width = 16; f.height = 9; f.epoch = 1000.0 + i * 0.5; f.offset_sec = i * 0.5;
            f.gray.assign(16 * 9, 0);
            if (i < 9) {
                int v = (i % 2) ? 200 : 40;
                for (int y = 3; y < 7; ++y)
                    for (int x = 6; x < 11; ++x) f.gray[y * 16 + x] = static_cast<uint8_t>(v);
            }
            MotionEvent ev;
            if (an.push(f, ev)) ++events;
        }
        chk(events == 1, "include_roi keeps motion inside the region");
    }

    // 12) 场景指纹相关性：相同 ≈1，无结构（纯平）= 0，反向 < 0
    {
        Sig a{}, b{};
        for (int i = 0; i < 64; ++i) {
            a[i] = i * 4;          // 单调渐变
            b[i] = 255 - i * 4;    // 反向渐变
        }
        Sig flat{}; flat.fill(128);
        chk(sig_corr(a, a) > 0.999, "scene corr identical ~1");
        chk(sig_corr(a, b) < -0.99, "scene corr inverted < 0");
        chk(sig_corr(a, flat) == 0, "scene corr flat = 0");
    }

    // 13) SceneWatcher：A 场景 40s -> B 场景 40s，产出 2 段、新段起点回溯不留空档
    {
        SceneOptions o;
        o.enabled = true;
        o.window_sec = 10;
        o.match_corr = 0.82;
        SceneWatcher w(o, "test.mp4");
        auto frame = [&](double t, bool vertical) {
            Frame f;
            f.width = 16; f.height = 9;
            f.epoch = 1000.0 + t;
            f.offset_sec = t;
            f.gray.assign(16 * 9, 0);
            for (int y = 0; y < 9; ++y)
                for (int x = 0; x < 16; ++x)
                    f.gray[y * 16 + x] = static_cast<uint8_t>(vertical ? (x < 8 ? 220 : 30)
                                                                       : (y < 4 ? 220 : 30));
            return f;
        };
        std::vector<SceneSegment> segs;
        for (int i = 0; i < 50; ++i) {   // 0..49s：前 20s A（竖直分界），后 30s B（水平分界）
            SceneSegment s;
            if (w.push(frame(i * 1.0, i < 20), s)) segs.push_back(s);
        }
        SceneSegment fin;
        if (w.finish(fin)) segs.push_back(fin);
        chk(segs.size() == 2, "scene watcher splits A->B into 2 segments");
        if (segs.size() == 2) {
            chk(segs[0].start == 1000.0 && segs[0].end == 1020.0,
                "scene A segment covers [0,20]s");
            chk(segs[1].start == 1020.0 && segs[1].end == 1049.0,
                "scene B segment backtracks to transition, no gap");
            chk(sig_corr(segs[0].sig, segs[1].sig) < 0.5,
                "scene A and B fingerprints are distinct");
        }
    }

    // 14) 链式重建：只与当前场景比（不回头）；短过渡段向前合并
    {
        SceneOptions o;
        o.flicker_sec = 30;
        o.match_corr = 0.82;
        Sig sa{}, sb{};
        for (int i = 0; i < 64; ++i) { sa[i] = (i % 8) * 30; sb[i] = (i / 8) * 30; }
        auto seg = [&](double t0, double t1, const Sig& s) {
            SceneSegment x;
            x.start = t0; x.end = t1; x.sig = s; x.source = "f.mp4";
            return x;
        };
        // A 长段 -> 短扰动 -> 又回到 A：应合并为 1 个场景
        {
            std::vector<SceneSegment> in = {seg(0, 100, sa), seg(100, 110, sb), seg(110, 200, sa)};
            auto tl = build_scenes(in, o);
            chk(tl.groups.size() == 1, "transient dip merges back into scene A");
        }
        // A -> B -> 再出现 A 的画面：不回头，开出第 3 个场景
        {
            std::vector<SceneSegment> in = {seg(0, 100, sa), seg(100, 300, sb), seg(300, 400, sa)};
            auto tl = build_scenes(in, o);
            chk(tl.groups.size() == 3, "no-return: A after B becomes scene C");
            chk(tl.groups[0].label == "A" && tl.groups[1].label == "B" && tl.groups[2].label == "C",
                "scene labels follow chronological order");
        }
    }

    // 15) 分段 JSON 往返 + 场景字母进位
    {
        SceneSegment s;
        s.start = make_epoch(TimeParts{2026, 11, 10, 10, 0, 0});
        s.end = s.start + 3600;
        s.source = "x.mp4";
        for (int i = 0; i < 64; ++i) s.sig[i] = i * 4;
        SceneSegment back;
        chk(parse_seg_line(seg_json(s), back) && std::fabs(back.start - s.start) < 1 &&
                back.source == "x.mp4" && back.sig[10] == s.sig[10],
            "scene segment json round trip");
        chk(scene_letter(0) == "A" && scene_letter(25) == "Z" && scene_letter(26) == "AA",
            "scene letter sequence");
    }

    // 16) 分析档位：归一化与显式覆盖优先级
    {
        chk(normalize_preset(" Fast ") == "fast" && normalize_preset("detailed") == "fine" &&
                normalize_preset("乱写") == "balanced",
            "preset normalization falls back to balanced");
        AppOptions pa;
        pa.fast_scan = true;            // 模拟 CLI --fast-scan（标志与值成对出现）
        pa.fast_scan_explicit = true;   // fine 档不得关掉它
        apply_preset(pa, "fine");
        chk(pa.fast_scan && pa.width_override == 320 && pa.cfg.num("scene", "window_sec", 0) == 5,
            "fine preset keeps explicit fast-scan, sets width/scene window");
        AppOptions pb;
        pb.width_explicit = true;
        pb.width_override = 480;
        apply_preset(pb, "fast");
        chk(pb.width_override == 480 && pb.fast_scan,
            "fast preset respects explicit width, forces fast-scan");
        AppOptions pc;
        apply_preset(pc, "balanced");
        chk(pc.width_override <= 0 && !pc.fast_scan,
            "balanced preset touches nothing");
    }

    // 17) Agent 任务规格校验（xc-task/1.0）
    {
        std::string err;
        chk(validate_task(parse_json("{\"schema\":\"xc-task/1.0\",\"op\":\"export\"}"), err) == 0,
            "task export valid");
        chk(validate_task(parse_json("{\"schema\":\"xc-task/1.0\",\"op\":\"analyze_folder\","
                                     "\"source\":{\"path\":\"D:/cam\"}}"), err) == 0,
            "task analyze_folder valid");
        chk(validate_task(parse_json("{\"schema\":\"bad\"}"), err) != 0,
            "task rejects wrong schema");
        chk(validate_task(parse_json("{\"schema\":\"xc-task/1.0\",\"op\":\"analyze_folder\"}"), err) != 0 &&
                err.find("source.path") != std::string::npos,
            "task analyze_folder requires source.path");
        chk(validate_task(parse_json("{\"schema\":\"xc-task/1.0\",\"op\":\"fly_to_moon\"}"), err) != 0,
            "task rejects unknown op");
        chk(validate_task(parse_json("{\"schema\":\"xc-task/1.0\",\"op\":\"analyze_source\","
                                     "\"source\":{\"url\":\"rtsp://x\"}}"), err) == 0,
            "task analyze_source with url valid");
    }

    // 18) Agent bundle：结构自包含、事件归一化（独立 out 目录，避免残留事件污染 test 7）
    {
        StoreOptions so;
        so.out_dir = "out/_selftest_agent";
        EventStore store(so);
        MotionEvent ev;
        ev.start = make_epoch(TimeParts{2026, 11, 10, 18, 16, 38});
        ev.end = ev.start + 3.0;
        ev.samples = 6;
        ev.motion_sum = 0.12;
        ev.peak = 0.04;
        ev.zones["中下"] = 6;
        ev.source = "";
        store.append(ev);
        AppOptions ba;
        ba.out_dir = "out/_selftest_agent";
        BundleOptions bo;
        std::string p = export_agent_bundle(ba, store, bo);
        std::string text;
        chk(read_text(p, text), "agent bundle written to latest.json");
        Json b = parse_json(text);
        const Json* schema = b.get("schema");
        const Json* dict = b.get("data_dictionary");
        const Json* summary = b.get("summary");
        chk(schema && schema->as_string() == "xc-agent-bundle/1.0", "bundle schema versioned");
        chk(dict && dict->get("event.zone") && dict->get("scene.label"),
            "bundle carries data dictionary");
        chk(summary && summary->get("total_events") &&
                static_cast<int>(summary->get("total_events")->as_num(0)) >= 1 &&
                summary->get("busiest_hour"),
            "bundle summary aggregates events");
        bool found_ev = false;
        if (b.get("events"))
            for (const Json& e : b.get("events")->arr) {
                if (e.get("zone") && e.get("zone")->as_string() == "中下" &&
                    e.get("scene") && e.get("start_hms") && !e.get("labels")) {
                    found_ev = true;
                }
            }
        chk(found_ev, "bundle events normalized (zone/scene present, legacy fields dropped)");
        chk(b.get("hourly") && b.get("hourly")->arr.size() == 24, "bundle has 24-hour histogram");
        chk(b.get("scenes") && b.get("truncated") != nullptr, "bundle has scenes + truncation flag");
    }

    std::cout << "--- selftest: " << pass << "/" << (pass + fail) << " passed ---\n";
    return fail == 0 ? 0 : 1;
}

// ---------------- 主流程 ----------------
int main(int argc, char** argv) {
#ifdef _WIN32
    SetConsoleOutputCP(CP_UTF8);
#endif
    AppOptions a;
    for (int i = 1; i < argc; ++i) {
        std::string k = argv[i];
        auto next = [&]() -> std::string {
            return (i + 1 < argc) ? argv[++i] : std::string();
        };
        if (k == "--config") a.config_path = next();
        else if (k == "--out") a.out_dir = next();
        else if (k == "--source") a.source = next();
        else if (k == "--dir") a.folder_dir = next();
        else if (k == "--ffmpeg") {
            a.ffmpeg = next();
            std::string p = normalize_path(a.ffmpeg);
            size_t at = p.rfind("ffmpeg");
            a.ffprobe = at == std::string::npos
                            ? "ffprobe"
                            : p.substr(0, at) + "ffprobe" + p.substr(at + 6);
        }
        else if (k == "--folder-once") a.folder_once = true;
        else if (k == "--folder-watch") a.folder_watch = true;
        else if (k == "--force") a.force = true;
        else if (k == "--dry-run") a.dry_run = true;
        else if (k == "--selftest") a.selftest = true;
        else if (k == "--jobs") a.jobs = std::atoi(next().c_str());
        else if (k == "--fast-scan") { a.fast_scan = true; a.fast_scan_explicit = true; }
        else if (k == "--max-seconds") a.max_seconds = std::atof(next().c_str());
        else if (k == "--fps") { a.fps_override = std::atof(next().c_str()); a.fps_explicit = true; }
        else if (k == "--width") { a.width_override = std::atoi(next().c_str()); a.width_explicit = true; }
        else if (k == "--preset") a.preset = next();
        else if (k == "--ha-url") a.ha.url = next();
        else if (k == "--ha-device") a.ha.device = next();
        else if (k == "--ha-push") a.ha.enabled = true;
        else if (k == "--ha-dry-run") a.ha_dry_run = true;
        else if (k == "--report-week") a.week_days = std::atoi(next().c_str());
        else if (k == "--report-scenes") a.report_scenes = true;
        else if (k == "--export") a.export_bundle = true;
        else if (k == "--from") a.from_day = next();
        else if (k == "--to") a.to_day = next();
        else if (k == "--task") a.task_path = next();
        else if (k == "--extract-clips") a.extract_clips = true;
        else if (k == "--console") a.console = true;
        else if (k == "--port") a.console_port = std::atoi(next().c_str());
        else if (k == "--help" || k == "-h") { usage(); return 0; }
        else { std::cerr << "unknown arg: " << k << "\n"; usage(); return 2; }
    }
    if (a.selftest) return run_selftest();
    if (!a.cfg.load(a.config_path))
        std::cerr << "[xc] config not found (" << a.config_path << "), using defaults\n";

    // ---- 任务模式：xc-task/1.0（AGENT_IO.md）。执行后 stdout 末行是结果 JSON ----
    if (!a.task_path.empty()) {
        std::string text;
        if (!read_text(a.task_path, text)) {
            std::cerr << "[xc] cannot read task file: " << a.task_path << "\n";
            return 2;
        }
        Json task = parse_json(text);
        std::string result_path = join_path(join_path(a.out_dir, "agent"),
                                            "result_latest.json");
        std::string result = xc::run_task(a, task, result_path);
        std::cout << "\n" << result << std::endl;  // 末行机器可读结果
        Json rj = parse_json(result);
        bool ok = rj.get("ok") && rj.get("ok")->b;
        return ok ? 0 : 3;
    }

    // HA 配置：命令行优先，否则读 [ha] 段，device 默认取 [camera] name
    a.ha.url = a.ha.url.empty() ? a.cfg.str("ha", "url", "") : a.ha.url;
    std::string cfg_dev = a.cfg.str("ha", "device", "");
    if (!cfg_dev.empty()) a.ha.device = cfg_dev;
    else if (a.ha.device == "livingroom") a.ha.device = a.cfg.str("camera", "name", "livingroom");
    if (!a.ha.enabled) a.ha.enabled = a.cfg.boolean("ha", "enabled", false);
    if (a.ha.enabled) {
        std::cout << "[xc] HA 上传已启用 -> " << (a.ha.url.empty() ? "(未配置 url，将跳过)" : a.ha.url)
                  << " device=" << a.ha.device << (a.ha_dry_run ? " [dry-run]" : "") << "\n";
    }

    // 分析档位：CLI 未指定 --preset 时取 [preset] name（默认 balanced）
    {
        std::string p = trim(a.preset);
        if (p.empty() || p == "balanced") {
            // 允许 config.toml 指定默认档；CLI 传过 --preset 时保持用户选择
            std::string cfg_p = a.cfg.str("preset", "name", "balanced");
            a.preset = (p.empty() ? cfg_p : p);
        }
        apply_preset(a, a.preset);
        std::cout << "[xc] 分析档位：" << a.preset
                  << (a.preset == "fast" ? "（极速：关键帧快扫 + 1fps + 160px + 场景窗口 20s）"
                      : a.preset == "fine" ? "（精细：2fps + 320px + 场景窗口 5s + 质心加倍）"
                                           : "（均衡：按 config.toml）")
                  << "\n";
    }

    StoreOptions so;
    so.out_dir = a.out_dir;
    so.merge_gap_sec = a.cfg.num("report", "merge_gap_sec", 90);
    EventStore store(so);
    SceneStore scene_store(a.out_dir);

    double realtime_fps = a.fps_override > 0 ? a.fps_override
                                            : a.cfg.num("camera", "sample_fps", 2.0);
    int width = a.width_override > 0 ? a.width_override
                                     : a.cfg.integer("analysis", "cpp_width", 160);

    std::vector<std::string> touched;

    // ---- 控制台模式：启动 Web 服务并打开仪表盘 ----
    if (a.console) {
        xc::ConsoleContext ctx;
        ctx.a = a;            // 含已配置好的 a.ha（webhook 上报）
        ctx.store = &store;
        ctx.scene_store = &scene_store;
        // 设备控制配置 [ha_control]（与 [ha] 上报相互独立）
        ctx.ha.base = a.cfg.str("ha_control", "base", "");
        ctx.ha.token = a.cfg.str("ha_control", "token", "");
        ctx.ha.device = a.cfg.str("ha_control", "device", a.cfg.str("camera", "name", "livingroom"));
        ctx.ha.enabled = a.cfg.boolean("ha_control", "enabled", false);
        ctx.ha.dry_run = a.cfg.boolean("ha_control", "dry_run", false);
        ctx.auto_discover = a.cfg.boolean("ha_control", "auto_discover", true);
        xc::WebServer server;
        xc::register_console_routes(server, ctx);
        int port = server.start(a.console_port);
        if (port == 0) {
            std::cerr << "[xc] 控制台启动失败：无法监听端口\n";
            return 1;
        }
        // 自动预置：已配置好就直接连 HA；base 空就后台扫局域网发现并写回配置
        xc::console_autopreset(ctx);
        std::string url = "http://127.0.0.1:" + std::to_string(port) + "/";
        std::cout << "[xc] 控制台已启动：" << url << "\n"
                  << "[xc] 按 Ctrl+C 退出\n";
        // 开机自启 / 无头场景可设 XC_NO_BROWSER=1 跳过自动开浏览器
        if (std::getenv("XC_NO_BROWSER") == nullptr) xc::open_browser(url);
        std::signal(SIGINT, [](int) { g_console_stop = 1; });
        while (!g_console_stop && server.running())
            std::this_thread::sleep_for(std::chrono::milliseconds(200));
        server.stop();
        wait_ha_drain();
        std::cout << "\n[xc] 控制台已退出\n";
        return 0;
    }

    // 单源（文件或 RTSP）
    if (!a.source.empty()) {
        bool rtsp = starts_with(lower(a.source), "rtsp://");
        double start_epoch = now_epoch();
        if (!rtsp) {
            double mt = file_mtime_epoch(a.source);
            double parsed = 0;
            if (parse_path_time(a.source, mt, parsed)) start_epoch = parsed;
            else {
                double dur = probe_duration(a.ffprobe, a.source);
                start_epoch = mt - dur;  // mtime - 时长倒推
            }
        }
        if (rtsp) {
            double delay = a.cfg.num("capture", "reconnect_delay_sec", 5);
            double deadline = a.max_seconds > 0 ? now_epoch() + a.max_seconds : 0;
            while (true) {
                analyze_stream(a, store, a.source, start_epoch, true, realtime_fps, width,
                               touched, {}, nullptr, nullptr, &scene_store);
                if (deadline > 0 && now_epoch() >= deadline) break;
                std::cout << "[xc] stream ended, reconnect in " << delay << "s\n";
                std::this_thread::sleep_for(std::chrono::milliseconds(
                    static_cast<int>(delay * 1000)));
            }
        } else {
            analyze_stream(a, store, a.source, start_epoch, false, realtime_fps, width,
                           touched, {}, nullptr, nullptr, &scene_store);
        }
    }

    // 存量目录（analyze_folder 定义在 main 之后，命名空间作用域）
    if (a.folder_once || a.folder_watch) {
        if (a.folder_once) analyze_folder(a, store, "", a.force, width, touched, {}, &scene_store);
        else {
            double poll = a.cfg.num("folder", "poll_sec", 30);
            while (true) {
                touched.clear();
                analyze_folder(a, store, "", a.force, width, touched, {}, &scene_store);
                std::this_thread::sleep_for(std::chrono::milliseconds(
                    static_cast<int>(std::max(1.0, poll) * 1000)));
            }
        }
    }

    if (a.source.empty() && !a.folder_once && !a.folder_watch && a.week_days <= 0 &&
        !a.extract_clips && !a.report_scenes && !a.export_bundle) {
        usage();
        std::cout << "\nNothing to do. Pass --source, --folder-once, --report-week, --report-scenes, --extract-clips, or --selftest.\n";
        return 0;
    }
    if (!touched.empty()) {
        std::sort(touched.begin(), touched.end());
        touched.erase(std::unique(touched.begin(), touched.end()), touched.end());
        for (const std::string& d : touched) {
            store.write_report(d);
            store.write_index(d);
        }
    }

    if (a.week_days > 0) {
        store.write_week_report(a.week_days);
        std::cout << "[xc] 周报已生成：" << join_path(store.reports_dir(), "week_" + std::to_string(a.week_days) + ".html") << "\n";
    }
    if (a.extract_clips) {
        std::vector<std::string> days = touched.empty() ? store.all_days() : touched;
        std::string clip_dir = join_path(a.out_dir, "clips");
        int n = 0;
        for (const std::string& d : days) {
            for (const Json& e : store.load_day(d)) {
                extract_clip(a, clip_dir, e);
                ++n;
            }
        }
        std::cout << "[xc] 事件片段抽取完成，共检查 " << n << " 条事件，产物在 " << clip_dir << "\n";
    }
    // 场景时间线：--report-scenes 独立生成；或跑完单源/目录分析后自动刷新
    SceneOptions scene_opt = make_scene_options(a.cfg);
    if (scene_opt.enabled &&
        (a.report_scenes || !a.source.empty() || a.folder_once || a.folder_watch)) {
        scene_store.reload();
        SceneTimeline tl = build_scenes(scene_store.segments(), scene_opt);
        write_scene_report(a.out_dir, tl.groups, tl.segs);
        std::cout << "[xc] 场景时间线已生成：" << join_path(join_path(a.out_dir, "reports"), "scenes.html")
                  << "（" << tl.groups.size() << " 个场景 / " << tl.segs.size() << " 个分段）\n";
    }
    // agent bundle：--export 导出（out/agent/latest.json，AGENT_IO.md）
    if (a.export_bundle) {
        BundleOptions bo;
        bo.from_day = a.from_day;
        bo.to_day = a.to_day;
        bo.preset = a.preset;
        std::string p = xc::export_agent_bundle(a, store, bo);
        std::cout << "[xc] agent bundle 已导出：" << p << "\n";
    }
    wait_ha_drain();  // 等异步 HA 上报发完再退出
    return 0;
}

// 扫一遍存量目录并分析（命名空间作用域版本，供 CLI 与控制台共用）。
// 文件级并行：候选先串行收集（仍受 max_files_per_run 限制），再交给 jobs 个 worker；
// 每个 worker 独立开 ffmpeg 子进程 + 独立分析器（状态机天然按文件隔离），
// EventStore 内部有锁，落盘/去重状态安全。
int xc::analyze_folder(const AppOptions& a, EventStore& store, const std::string& dir_in,
                   bool force, int width, std::vector<std::string>& touched,
                   std::function<void(const std::string&)> log, SceneStore* scenes) {
    std::string dir = dir_in.empty()
                          ? (a.folder_dir.empty() ? a.cfg.str("folder", "dir", "")
                                                  : a.folder_dir)
                          : dir_in;
    if (dir.empty()) {
        std::cerr << "[xc] [folder] dir is empty; use --dir <path>\n";
        return 0;
    }
    if (!is_dir(dir)) {
        std::cerr << "[xc] folder not found: " << dir << "\n";
        return 0;
    }
    std::vector<std::string> exts = a.cfg.str_array("folder", "extensions");
    if (exts.empty()) exts = {".mp4", ".mkv", ".avi", ".mov", ".ts"};
    bool recursive = a.cfg.boolean("folder", "recursive", true);
    int max_files = a.cfg.integer("folder", "max_files_per_run", 20);
    double min_mb = a.cfg.num("folder", "min_file_mb", 0.2);
    double stable = a.cfg.num("folder", "stable_sec", 20);
    double fps = a.fps_override > 0 ? a.fps_override : a.cfg.num("folder", "sample_fps", 1.0);
    auto files = list_files(dir, exts, recursive, 6, 500);

    // 候选收集（串行）：过滤大小 / 未写完 / 已处理，时间还原也在这里做（ffprobe 慢，别进 worker）
    struct Cand {
        std::string path, key;
        int64_t sz = 0, sig = 0;
        double start_epoch = 0;
    };
    std::vector<Cand> cands;
    for (const std::string& p : files) {
        if (static_cast<int>(cands.size()) >= max_files) break;
        int64_t sz = file_size(p);
        int64_t sig = file_signature(p);  // 去重签名（毫秒）
        double mt_epoch = file_mtime_epoch(p);
        if (sz < 0 || sz < static_cast<int64_t>(min_mb * 1024 * 1024)) continue;
        double age = now_epoch() - mt_epoch;
        if (stable > 0 && age < stable) continue;
        std::string key = to_lower_path_key(p);
        if (!force && store.already(key, sz, sig)) continue;
        if (a.dry_run) {
            std::lock_guard<std::mutex> lk(g_log_mtx);
            std::cout << "[dry] " << p << "\n";
            continue;
        }
        Cand c;
        c.path = p;
        c.key = key;
        c.sz = sz;
        c.sig = sig;
        if (!parse_path_time(p, mt_epoch, c.start_epoch)) {
            double dur = probe_duration(a.ffprobe, p);
            c.start_epoch = mt_epoch - dur;  // mtime - 时长倒推
        }
        cands.push_back(std::move(c));
    }
    // 按录像起始时间排序：日志与事件按时间线走，场景分段也更直观
    // （场景重建本身与处理顺序无关，这里只为可读性）
    std::sort(cands.begin(), cands.end(),
              [](const Cand& x, const Cand& y) { return x.start_epoch < y.start_epoch; });

    int jobs = clamp_jobs(a.jobs);
    if (static_cast<int>(cands.size()) < jobs)
        jobs = std::max<int>(1, static_cast<int>(cands.size()));
    {
        std::lock_guard<std::mutex> lk(g_log_mtx);
        std::cout << "[folder] jobs=" << jobs << " fast_scan=" << (a.fast_scan ? "on" : "off")
                  << " candidates=" << cands.size() << "\n";
    }
    if (log) log("[folder] jobs=" + std::to_string(jobs)
                 + " candidates=" + std::to_string(cands.size()));

    auto t_all0 = std::chrono::steady_clock::now();
    std::atomic<int> next_idx{0};
    std::atomic<int> done{0};
    std::atomic<int> events_total{0};
    double video_total = 0;              // 由 vid_mtx 保护累加
    std::mutex touched_mtx;
    std::mutex vid_mtx;

    auto worker = [&]() {
        for (;;) {
            int idx = next_idx.fetch_add(1);
            if (idx >= static_cast<int>(cands.size())) break;
            const Cand& c = cands[idx];
            {
                std::lock_guard<std::mutex> lk(g_log_mtx);
                std::cout << "[folder] " << (idx + 1) << "/" << cands.size() << " " << c.path
                          << " start=" << fmt_iso(c.start_epoch) << "\n";
            }
            if (log) log("[folder] " + c.path + " start=" + fmt_iso(c.start_epoch));

            // touched/events 用各 worker 的局部向量，最后合并（analyze_stream 会往里 push）
            std::vector<std::string> local_touched;
            std::vector<std::string> withdrawn = store.remove_source(c.path);
            local_touched.insert(local_touched.end(), withdrawn.begin(), withdrawn.end());

            auto t0 = std::chrono::steady_clock::now();
            double vid = 0;
            int n = analyze_stream(a, store, c.path, c.start_epoch, false, fps, width,
                                   local_touched, {}, nullptr, &vid, scenes);
            double wall = std::chrono::duration<double>(
                std::chrono::steady_clock::now() - t0).count();
            store.mark(c.key, c.sz, c.sig, c.path, n);
            {
                std::lock_guard<std::mutex> lk(touched_mtx);
                touched.insert(touched.end(), local_touched.begin(), local_touched.end());
            }
            {
                std::lock_guard<std::mutex> lk(vid_mtx);
                video_total += vid;
            }
            events_total.fetch_add(n);
            done.fetch_add(1);
            double speed = wall > 0.05 ? vid / wall : 0;
            std::lock_guard<std::mutex> lk(g_log_mtx);
            std::cout << "[folder] done " << (idx + 1) << "/" << cands.size() << " "
                      << base_name(c.path) << " events=" << n
                      << " wall=" << num_str(wall) << "s video=" << num_str(vid) << "s"
                      << (speed > 0.05 ? " (" + num_str(speed) + "x realtime)" : "")
                      << "\n";
        }
    };

    std::vector<std::thread> pool;
    for (int i = 0; i < jobs; ++i) pool.emplace_back(worker);
    for (auto& t : pool) t.join();

    store.flush_state();
    std::sort(touched.begin(), touched.end());
    touched.erase(std::unique(touched.begin(), touched.end()), touched.end());
    if (a.cfg.boolean("folder", "auto_report", true)) {
        for (const std::string& d : touched) store.write_report(d);
    }
    if (a.cfg.boolean("folder", "write_index", true)) {
        for (const std::string& d : touched) store.write_index(d);
    }
    // 场景分段落盘后重建时间线（analyze_stream 里已经撤旧+追加了本批分段）
    if (scenes) {
        SceneOptions scene_opt = make_scene_options(a.cfg);
        if (scene_opt.enabled) {
            SceneTimeline tl = build_scenes(scenes->segments(), scene_opt);
            write_scene_report(a.out_dir, tl.groups, tl.segs);
        }
    }
    double wall_total = std::chrono::duration<double>(
        std::chrono::steady_clock::now() - t_all0).count();
    std::string agg;
    if (wall_total > 0.05 && video_total > 0)
        agg = " (aggregate " + num_str(video_total / wall_total) + "x realtime, jobs="
              + std::to_string(jobs) + ")";
    std::cout << "[folder] processed " << done.load() << " file(s), "
              << events_total.load() << " event(s), " << touched.size()
              << " day(s) touched; wall=" << num_str(wall_total)
              << "s video=" << num_str(video_total) << "s" << agg << "\n";
    return done.load();
}
