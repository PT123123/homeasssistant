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

#include "analysis.h"
#include "analyzer.h"
#include "console.h"
#include "framesource.h"
#include "ha_upload.h"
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
        << "  --force             re-analyze files already in processed.json\n"
        << "  --dry-run           list candidates only, do not analyze\n"
        << "  --max-seconds <n>   stop realtime source after N seconds\n"
        << "  --fps <n>           override sample fps\n"
        << "  --width <n>         analysis width (height = width*9/16)\n"
        << "  --ffmpeg <path>     ffmpeg executable (default: ffmpeg)\n"
        << "  --report-week <n>   write a weekly report over the last n days\n"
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

static AnalyzerOptions make_analyzer_options(const AppOptions& a, double fps) {
    AnalyzerOptions o;
    o.fps = fps;
    o.min_area_ratio = a.cfg.num("motion", "min_area_ratio", 0.005);
    o.min_duration_sec = a.cfg.num("motion", "min_duration_sec", 1.5);
    o.idle_timeout_sec = a.cfg.num("motion", "idle_timeout_sec", 6.0);
    o.global_motion_reject = a.cfg.boolean("motion", "global_motion_reject", true);
    o.global_motion_ratio = a.cfg.num("motion", "global_motion_ratio", 0.55);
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
    return s;
}

// 前向声明：HA 上报（定义见下方）
static void push_ha(const AppOptions& a, const MotionEvent& ev);

// 分析一路源，返回产生的事件数
int xc::analyze_stream(const AppOptions& a, EventStore& store, const std::string& input,
                   double start_epoch, bool realtime, double fps, int width,
                   std::vector<std::string>& touched_days,
                   std::function<void(const MotionEvent&)> on_event,
                   std::atomic<bool>* stop) {
    FrameSource src;
    if (!src.open(make_source_options(a, fps, width, input, start_epoch))) {
        std::cerr << "[xc] cannot open source: " << input << "\n";
        return 0;
    }
    Analyzer analyzer(make_analyzer_options(a, fps));
    analyzer.set_source(realtime ? "" : input);
    analyzer.reset_background();

    int count = 0;
    double deadline = a.max_seconds > 0 ? now_epoch() + a.max_seconds : 0;
    Frame f;
    while (src.next(f)) {
        if (stop && stop->load()) break;
        MotionEvent ev;
        if (analyzer.push(f, ev)) {
            store.append(ev);
            touched_days.push_back(fmt_day(ev.start));
            ++count;
            std::cout << "[event] " << fmt_hms(ev.start) << "-" << fmt_hms(ev.end)
                      << " " << num_str(ev.duration()) << "s zone=" << ev.zone() << "\n";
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
    src.close();
    return count;
}

// HA 上报（若启用）。失败仅记录，不影响分析主流程。
static void push_ha(const AppOptions& a, const MotionEvent& ev) {
    if (!a.ha.enabled || a.ha.url.empty()) return;
    std::string body = ha_payload(a.ha.device, ev);
    if (a.ha_dry_run) {
        std::cout << "[ha-dry] " << body << "\n";
        return;
    }
    bool ok = ha_push_event(a.ha, ev);
    std::cout << "[ha] " << (ok ? "ok" : "FAIL") << " -> " << a.ha.url << "\n";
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
        else if (k == "--max-seconds") a.max_seconds = std::atof(next().c_str());
        else if (k == "--fps") a.fps_override = std::atof(next().c_str());
        else if (k == "--width") a.width_override = std::atoi(next().c_str());
        else if (k == "--ha-url") a.ha.url = next();
        else if (k == "--ha-device") a.ha.device = next();
        else if (k == "--ha-push") a.ha.enabled = true;
        else if (k == "--ha-dry-run") a.ha_dry_run = true;
        else if (k == "--report-week") a.week_days = std::atoi(next().c_str());
        else if (k == "--extract-clips") a.extract_clips = true;
        else if (k == "--console") a.console = true;
        else if (k == "--port") a.console_port = std::atoi(next().c_str());
        else if (k == "--help" || k == "-h") { usage(); return 0; }
        else { std::cerr << "unknown arg: " << k << "\n"; usage(); return 2; }
    }
    if (a.selftest) return run_selftest();
    if (!a.cfg.load(a.config_path))
        std::cerr << "[xc] config not found (" << a.config_path << "), using defaults\n";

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

    StoreOptions so;
    so.out_dir = a.out_dir;
    so.merge_gap_sec = a.cfg.num("report", "merge_gap_sec", 90);
    EventStore store(so);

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
        xc::open_browser(url);
        std::signal(SIGINT, [](int) { g_console_stop = 1; });
        while (!g_console_stop && server.running())
            std::this_thread::sleep_for(std::chrono::milliseconds(200));
        server.stop();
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
                analyze_stream(a, store, a.source, start_epoch, true, realtime_fps, width, touched);
                if (deadline > 0 && now_epoch() >= deadline) break;
                std::cout << "[xc] stream ended, reconnect in " << delay << "s\n";
                std::this_thread::sleep_for(std::chrono::milliseconds(
                    static_cast<int>(delay * 1000)));
            }
        } else {
            analyze_stream(a, store, a.source, start_epoch, false, realtime_fps, width, touched);
        }
    }

    // 存量目录（analyze_folder 定义在 main 之后，命名空间作用域）
    if (a.folder_once || a.folder_watch) {
        if (a.folder_once) analyze_folder(a, store, "", a.force, width, touched, {});
        else {
            double poll = a.cfg.num("folder", "poll_sec", 30);
            while (true) {
                touched.clear();
                analyze_folder(a, store, "", a.force, width, touched, {});
                std::this_thread::sleep_for(std::chrono::milliseconds(
                    static_cast<int>(std::max(1.0, poll) * 1000)));
            }
        }
    }

    if (a.source.empty() && !a.folder_once && !a.folder_watch && a.week_days <= 0 && !a.extract_clips) {
        usage();
        std::cout << "\nNothing to do. Pass --source, --folder-once, --report-week, --extract-clips, or --selftest.\n";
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
    return 0;
}

// 扫一遍存量目录并分析（命名空间作用域版本，供 CLI 与控制台共用）
int xc::analyze_folder(const AppOptions& a, EventStore& store, const std::string& dir_in,
                   bool force, int width, std::vector<std::string>& touched,
                   std::function<void(const std::string&)> log) {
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
    int done = 0;
    for (const std::string& p : files) {
        int64_t sz = file_size(p);
        int64_t sig = file_signature(p);  // 去重签名（毫秒）
        double mt_epoch = file_mtime_epoch(p);  // 真实修改时间（Unix 秒）
        if (sz < 0 || sz < static_cast<int64_t>(min_mb * 1024 * 1024)) continue;
        double age = now_epoch() - mt_epoch;
        if (stable > 0 && age < stable) continue;
        std::string key = to_lower_path_key(p);
        if (!force && store.already(key, sz, sig)) continue;
        if (a.dry_run) { std::cout << "[dry] " << p << "\n"; continue; }
        std::vector<std::string> withdrawn = store.remove_source(p);
        touched.insert(touched.end(), withdrawn.begin(), withdrawn.end());
        double start_epoch = 0;
        if (!parse_path_time(p, mt_epoch, start_epoch)) {
            double dur = probe_duration(a.ffprobe, p);
            start_epoch = mt_epoch - dur;
        }
        std::cout << "[folder] " << p << " start=" << fmt_iso(start_epoch) << "\n";
        if (log) log("[folder] " + p + " start=" + fmt_iso(start_epoch));
        int n = analyze_stream(a, store, p, start_epoch, false, fps, width, touched);
        store.mark(key, sz, sig, p, n);
        if (++done >= max_files) break;
    }
    store.flush_state();
    std::sort(touched.begin(), touched.end());
    touched.erase(std::unique(touched.begin(), touched.end()), touched.end());
    if (a.cfg.boolean("folder", "auto_report", true)) {
        for (const std::string& d : touched) store.write_report(d);
    }
    if (a.cfg.boolean("folder", "write_index", true)) {
        for (const std::string& d : touched) store.write_index(d);
    }
    std::cout << "[folder] processed " << done << " file(s), " << touched.size()
              << " day(s) touched\n";
    return done;
}
