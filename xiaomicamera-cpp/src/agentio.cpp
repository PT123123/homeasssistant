#include "agentio.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <fstream>
#include <iostream>
#include <map>
#include <sstream>

#include "scene.h"

namespace xc {

static std::string d_str(double v, int digits) {
    char b[64];
    std::snprintf(b, sizeof(b), "%.*f", digits, v);
    return b;
}

// ---------------- 数据字典（也内嵌进 bundle，agent 读一次就会解释所有字段） ----------------
static const char* DATA_DICTIONARY = R"DD({
 "time": "所有时间为 ISO-8601 本地时区字符串（无 UTC 偏移标注）；*_epoch 字段为 Unix 秒",
 "motion": "运动 = 相邻采样帧灰度图中差值超阈值的像素占比（分析图为 160 或 320 宽灰度）；已抑制整帧亮度突变（开关灯）与全画面变化（云台转动）",
 "event.date": "事件开始所在日（本地时区）",
 "event.start/end": "ISO 本地时间",
 "event.duration_sec": "事件持续秒数",
 "event.zone": "画面 3x3 九宫格中运动像素最多的格：左上/中上/右上/左中/中中/右中/左下/中下/右下",
 "event.peak_motion": "事件内最大运动像素占比，0~1",
 "event.mean_motion": "事件内平均运动像素占比，0~1",
 "event.samples": "参与判定的采样帧数（采样密度与档位相关：fast≈0.5fps、balanced 1fps、fine 2fps）",
 "event.centroids": "质心轨迹，元素为 [事件内相对秒, 归一化x 0~1, 归一化y 0~1]；y=0 是画面顶部",
 "event.scene": "摄像头摆放阶段编号（A/B/C…按时间顺序；A→B 之后不会回到 A）",
 "event.source_path": "产生事件的录像文件路径（实时流产生的为空串）",
 "event.clip_offset_sec": "事件起点在源录像内的秒数（回看定位用）",
 "scene.label": "摆放阶段编号，按时间顺序字母编号（超过 26 个进位为 AA…）",
 "summary.hourly": "24 个数 = 各小时（本地时区 0-23 点）累计活动秒数",
 "summary.top_zones": "按事件数排序的活动区域分布",
 "device": "摄像头逻辑名，来自 config [camera] name"
})DD";

// ---------------- 结果 JSON 构造 ----------------
static Json mk_str(const std::string& s) { Json x; x.kind = Json::Kind::Str; x.str = s; return x; }
static Json mk_num(double v) { Json x; x.kind = Json::Kind::Num; x.num = v; return x; }
static Json mk_bool(bool b) { Json x; x.kind = Json::Kind::Bool; x.b = b; return x; }

static Json mk_result(bool ok, const std::string& op, const std::string& bundle,
                      const std::vector<std::string>& artifacts, const std::string& question,
                      double elapsed, const std::string& out_dir,
                      const std::string& error, Json extra = Json()) {
    Json r;
    r.kind = Json::Kind::Obj;
    r.obj["schema"] = mk_str("xc-task-result/1.0");
    r.obj["ok"] = mk_bool(ok);
    r.obj["op"] = mk_str(op);
    if (!bundle.empty()) r.obj["bundle"] = mk_str(bundle);
    Json art; art.kind = Json::Kind::Arr;
    for (const auto& p : artifacts) art.arr.push_back(mk_str(p));
    r.obj["artifacts"] = art;
    r.obj["question"] = mk_str(question);
    r.obj["elapsed_sec"] = mk_num(std::round(elapsed * 10) / 10.0);
    r.obj["out_dir"] = mk_str(out_dir);
    if (extra.kind == Json::Kind::Obj)
        for (const auto& kv : extra.obj) r.obj[kv.first] = kv.second;
    if (!error.empty()) r.obj["error"] = mk_str(error);
    return r;
}

// ---------------- bundle ----------------
static std::string day_in_range(const std::string& day, const BundleOptions& opt) {
    if (!opt.from_day.empty() && day < opt.from_day) return "";
    if (!opt.to_day.empty() && day > opt.to_day) return "";
    return day;
}

std::string export_agent_bundle(const AppOptions& a, EventStore& store,
                                const BundleOptions& opt) {
    // 1) 收集范围内事件（按开始时间排序）
    std::vector<std::string> days;
    for (const std::string& d : store.all_days())
        if (!day_in_range(d, opt).empty()) days.push_back(d);
    std::vector<Json> events;
    for (const std::string& d : days) {
        std::vector<Json> evs = store.load_day(d);
        events.insert(events.end(), evs.begin(), evs.end());
    }
    std::sort(events.begin(), events.end(), [](const Json& x, const Json& y) {
        const Json* a2 = x.get("start");
        const Json* b2 = y.get("start");
        return (a2 ? a2->as_string() : "") < (b2 ? b2->as_string() : "");
    });
    bool truncated = events.size() > opt.max_events;
    if (truncated) events.resize(opt.max_events);

    // 2) 场景时间线
    SceneOptions scene_opt = make_scene_options(a.cfg);
    SceneTimeline tl = load_scene_timeline(a.out_dir, scene_opt);

    // 3) 聚合：逐日 / 逐小时 / 区域
    std::map<std::string, double> day_sec, day_events;
    std::array<double, 24> hourly{};
    std::map<std::string, std::pair<int, double>> zones;  // zone -> (events, active_sec)
    double total_active = 0;
    std::string first_ev, last_ev, longest_start;
    double longest = 0;
    for (const Json& e : events) {
        double dur = e.get("duration_sec") ? e.get("duration_sec")->as_num(0) : 0;
        std::string st = e.get("start") ? e.get("start")->as_string() : "";
        std::string day = st.size() >= 10 ? st.substr(0, 10) : "";
        total_active += dur;
        if (!day.empty()) { day_sec[day] += dur; day_events[day] += 1; }
        if (st.size() >= 13) {
            int h = std::atoi(st.substr(11, 2).c_str());
            if (h >= 0 && h < 24) hourly[static_cast<size_t>(h)] += dur;
        }
        const Json* z = e.get("zone");
        if (z && !z->as_string().empty()) {
            auto& p = zones[z->as_string()];
            p.first += 1;
            p.second += dur;
        }
        if (first_ev.empty()) first_ev = st;
        last_ev = st;
        if (dur > longest) { longest = dur; longest_start = st; }
    }
    int busiest_hour = 0;
    for (int i = 1; i < 24; ++i) if (hourly[static_cast<size_t>(i)] > hourly[static_cast<size_t>(busiest_hour)]) busiest_hour = i;

    // 4) 序列化
    std::ostringstream o;
    o << "{\n"
      << " \"schema\":\"xc-agent-bundle/1.0\",\n"
      << " \"generated_at\":" << json_quote(fmt_iso(now_epoch())) << ",\n"
      << " \"tool\":\"xiaomicamera-cpp\",\n"
      << " \"device\":" << json_quote(a.cfg.str("camera", "name", "livingroom")) << ",\n"
      << " \"preset\":" << json_quote(opt.preset.empty() ? a.preset : opt.preset) << ",\n"
      << " \"range\":{\"from\":" << json_quote(opt.from_day) << ",\"to\":" << json_quote(opt.to_day) << "},\n"
      << " \"data_dictionary\":" << DATA_DICTIONARY << ",\n"
      << " \"summary\":{\n"
      << "  \"total_events\":" << events.size() << ",\n"
      << "  \"total_active_sec\":" << d_str(total_active, 1) << ",\n"
      << "  \"days_with_events\":" << day_events.size() << ",\n"
      << "  \"first_event\":" << json_quote(first_ev) << ",\n"
      << "  \"last_event\":" << json_quote(last_ev) << ",\n"
      << "  \"busiest_hour\":" << busiest_hour << ",\n"
      << "  \"longest_event_start\":" << json_quote(longest_start) << ",\n"
      << "  \"longest_event_sec\":" << d_str(longest, 1) << ",\n"
      << "  \"scene_count\":" << tl.groups.size() << ",\n"
      << "  \"truncated\":" << (truncated ? "true" : "false") << "\n"
      << " },\n"
      << " \"hourly\":[";
    for (int i = 0; i < 24; ++i) o << (i ? "," : "") << d_str(hourly[static_cast<size_t>(i)], 1);
    o << "],\n";

    o << " \"daily\":[";
    bool first = true;
    for (const auto& kv : day_events) {
        if (!first) o << ",";
        first = false;
        o << "{\"date\":" << json_quote(kv.first)
          << ",\"events\":" << static_cast<int>(kv.second)
          << ",\"active_sec\":" << d_str(day_sec[kv.first], 1) << "}";
    }
    o << "],\n";

    std::vector<std::pair<std::string, std::pair<int, double>>> zone_list(zones.begin(), zones.end());
    std::sort(zone_list.begin(), zone_list.end(),
              [](const auto& x, const auto& y) { return x.second.first > y.second.first; });
    o << " \"top_zones\":[";
    first = true;
    for (const auto& kv : zone_list) {
        if (!first) o << ",";
        first = false;
        o << "{\"zone\":" << json_quote(kv.first) << ",\"events\":" << kv.second.first
          << ",\"active_sec\":" << d_str(kv.second.second, 1) << "}";
    }
    o << "],\n";

    o << " \"scenes\":[";
    first = true;
    for (const SceneGroup& g : tl.groups) {
        if (!first) o << ",";
        first = false;
        std::map<std::string, int> files;
        for (size_t idx : g.member_idx)
            if (!tl.segs[idx].source.empty()) files[tl.segs[idx].source]++;
        o << "{\"label\":" << json_quote(g.label)
          << ",\"start\":" << json_quote(fmt_iso(g.start))
          << ",\"end\":" << json_quote(fmt_iso(g.end))
          << ",\"duration_sec\":" << d_str(g.end - g.start, 1)
          << ",\"segments\":" << g.member_idx.size()
          << ",\"files\":" << files.size() << "}";
    }
    o << "],\n";

    // 归一化事件（丢弃对 agent 无意义的占位字段：labels/motion_dir/mean_flow/blur/bbox/clip/keyframes）
    o << " \"events\":[";
    first = true;
    for (const Json& e : events) {
        if (!first) o << ",";
        first = false;
        auto gs = [&](const char* k) -> std::string {
            const Json* p = e.get(k);
            return p ? p->as_string() : "";
        };
        auto gn = [&](const char* k) -> double {
            const Json* p = e.get(k);
            return p ? p->as_num(0) : 0;
        };
        std::string start_iso = gs("start");
        std::string sc = scene_label_at(tl.groups, parse_iso_epoch(start_iso));
        std::string src = gs("source");
        o << "{\"date\":" << json_quote(start_iso.substr(0, 10))
          << ",\"start\":" << json_quote(start_iso)
          << ",\"end\":" << json_quote(gs("end"))
          << ",\"start_hms\":" << json_quote(gs("start_hms"))
          << ",\"duration_sec\":" << d_str(gn("duration_sec"), 1)
          << ",\"samples\":" << static_cast<int>(gn("samples"))
          << ",\"zone\":" << json_quote(gs("zone"))
          << ",\"peak_motion\":" << d_str(gn("peak_motion"), 4)
          << ",\"mean_motion\":" << d_str(gn("mean_motion"), 4)
          << ",\"scene\":" << json_quote(sc)
          << ",\"source_path\":" << json_quote(src)
          << ",\"source_file\":" << json_quote(src.empty() ? "" : base_name(src))
          << ",\"clip_offset_sec\":" << d_str(gn("clip_offset_sec"), 1)
          << ",\"centroids\":[";
        if (e.get("centroid_path")) {
            bool f2 = true;
            for (const Json& c : e.get("centroid_path")->arr) {
                if (!f2) o << ",";
                f2 = false;
                o << "[" << d_str(c.arr.size() > 0 ? c.arr[0].as_num(0) : 0, 1)
                  << "," << d_str(c.arr.size() > 1 ? c.arr[1].as_num(0) : 0, 3)
                  << "," << d_str(c.arr.size() > 2 ? c.arr[2].as_num(0) : 0, 3) << "]";
            }
        }
        o << "]}";
    }
    o << "],\n";

    o << " \"truncated\":" << (truncated ? "true" : "false") << ",\n"
      << " \"counts\":{\"events\":" << events.size() << ",\"scenes\":" << tl.groups.size()
      << ",\"daily\":" << day_events.size() << "}\n"
      << "}\n";

    // 5) 落盘：<out>/agent/bundle_<ts>.json + <out>/agent/latest.json
    std::string agent_dir = join_path(a.out_dir, "agent");
    make_dirs(agent_dir);
    std::string ts_name = "bundle_" + fmt_day(now_epoch()) + "_" +
                          std::to_string(static_cast<long long>(now_epoch())) + ".json";
    write_text(join_path(agent_dir, ts_name), o.str());
    std::string latest = join_path(agent_dir, "latest.json");
    write_text(latest, o.str());
    return latest;
}

// ---------------- 任务规格 ----------------
int validate_task(const Json& t, std::string& err) {
    err.clear();
    if (t.kind != Json::Kind::Obj || t.obj.empty()) { err = "task 必须是 JSON 对象"; return 1; }
    const Json* schema = t.get("schema");
    if (!schema || schema->as_string() != "xc-task/1.0") {
        err = "schema 必须是 \"xc-task/1.0\""; return 1;
    }
    const Json* op = t.get("op");
    if (!op) { err = "缺少 op"; return 1; }
    std::string o = op->as_string();
    if (o == "export" || o == "scene_report" || o == "week_report") return 0;
    if (o == "analyze_folder") {
        const Json* s = t.get("source");
        if (!s || !s->get("path") || s->get("path")->as_string().empty()) {
            err = "analyze_folder 需要 source.path（录像目录）"; return 1;
        }
        return 0;
    }
    if (o == "analyze_source") {
        const Json* s = t.get("source");
        if (!s || (!s->get("path") && !s->get("url"))) {
            err = "analyze_source 需要 source.path（文件）或 source.url（rtsp://）"; return 1;
        }
        return 0;
    }
    err = "未知 op：" + o + "（支持 export / analyze_folder / analyze_source / scene_report / week_report）";
    return 1;
}

static std::string t_str(const Json& t, const char* k, const std::string& dflt) {
    const Json* p = t.get(k);
    return (p && !p->as_string().empty()) ? p->as_string() : dflt;
}
static double t_num(const Json& t, const char* k, double dflt) {
    const Json* p = t.get(k);
    return p ? p->as_num(dflt) : dflt;
}
static bool t_bool(const Json& t, const char* k, bool dflt) {
    const Json* p = t.get(k);
    return p ? p->b : dflt;
}

// 任务覆盖项 → AppOptions
static AppOptions task_options(const AppOptions& base, const Json& task, std::string& out_dir) {
    AppOptions a = base;
    out_dir = t_str(task, "out_dir", base.out_dir);
    a.out_dir = out_dir;
    a.preset = t_str(task, "preset", "");
    apply_preset(a, a.preset);
    int jobs = static_cast<int>(t_num(task, "jobs", 0));
    if (jobs > 0) a.jobs = jobs;
    a.force = t_bool(task, "force", false);
    return a;
}

std::string run_task(const AppOptions& base, const Json& task,
                     const std::string& result_path) {
    std::string err;
    if (validate_task(task, err) != 0) {
        Json r = mk_result(false, "", "", {}, "", 0, base.out_dir, err);
        std::string out = json_stringify(r, -1);
        write_text(result_path, out + "\n");
        return out;
    }

    std::string out_dir;
    AppOptions a = task_options(base, task, out_dir);
    StoreOptions so;
    so.out_dir = a.out_dir;
    EventStore store(so);
    SceneStore scene_store(a.out_dir);

    std::string op = t_str(task, "op", "export");
    const Json* srcp = task.get("source");
    std::string src_path = (srcp && srcp->get("path")) ? srcp->get("path")->as_string() : "";
    std::string src_url = (srcp && srcp->get("url")) ? srcp->get("url")->as_string() : "";
    const Json* range = task.get("range");
    BundleOptions bo;
    if (range) {
        bo.from_day = range->get("from") ? range->get("from")->as_string() : "";
        bo.to_day = range->get("to") ? range->get("to")->as_string() : "";
    }
    bo.max_events = static_cast<size_t>(t_num(task, "max_events", 5000));
    bo.preset = a.preset;
    std::string question = t_str(task, "question", "");

    double t0 = now_epoch();
    bool ok = true;
    std::string error, bundle_path;
    std::vector<std::string> artifacts;
    Json extra;
    extra.kind = Json::Kind::Obj;

    if (op == "export") {
        bundle_path = export_agent_bundle(a, store, bo);
        artifacts.push_back(bundle_path);
    } else if (op == "scene_report") {
        SceneOptions sopt = make_scene_options(a.cfg);
        SceneTimeline tl = build_scenes(scene_store.segments(), sopt);
        write_scene_report(a.out_dir, tl.groups, tl.segs);
        artifacts.push_back(join_path(join_path(a.out_dir, "reports"), "scenes.html"));
        bundle_path = export_agent_bundle(a, store, bo);
        artifacts.push_back(bundle_path);
        extra.obj["scene_count"] = mk_num(static_cast<double>(tl.groups.size()));
    } else if (op == "week_report") {
        int n = static_cast<int>(t_num(task, "days", 7));
        if (n <= 0) n = 7;
        store.write_week_report(n);
        artifacts.push_back(join_path(join_path(a.out_dir, "reports"),
                                      "week_" + std::to_string(n) + ".html"));
    } else if (op == "analyze_folder") {
        int width = a.width_override > 0 ? a.width_override
                                         : a.cfg.integer("analysis", "cpp_width", 160);
        std::vector<std::string> touched;
        int n = analyze_folder(a, store, src_path, a.force, width, touched, {}, &scene_store);
        SceneOptions sopt = make_scene_options(a.cfg);
        SceneTimeline tl = build_scenes(scene_store.segments(), sopt);
        write_scene_report(a.out_dir, tl.groups, tl.segs);
        bundle_path = export_agent_bundle(a, store, bo);
        artifacts.push_back(join_path(join_path(a.out_dir, "reports"), "scenes.html"));
        artifacts.push_back(bundle_path);
        extra.obj["files_processed"] = mk_num(static_cast<double>(n));
        extra.obj["scene_count"] = mk_num(static_cast<double>(tl.groups.size()));
    } else if (op == "analyze_source") {
        bool rtsp = starts_with(lower(src_url.empty() ? src_path : src_url), "rtsp://");
        std::string input = src_url.empty() ? src_path : src_url;
        double start_epoch = now_epoch();
        if (!rtsp && !src_path.empty()) {
            double mt = file_mtime_epoch(src_path), parsed = 0;
            if (!parse_path_time(src_path, mt, parsed)) parsed = mt - probe_media_duration(a, src_path);
            start_epoch = parsed;
        }
        int width = a.width_override > 0 ? a.width_override
                                         : a.cfg.integer("analysis", "cpp_width", 160);
        double fps = a.fps_override > 0 ? a.fps_override : a.cfg.num("camera", "sample_fps", 2.0);
        std::vector<std::string> touched;
        a.max_seconds = t_num(task, "max_seconds", a.max_seconds);
        if (rtsp && a.max_seconds <= 0) a.max_seconds = 60;  // rtsp 不允许无限跑
        int n = analyze_stream(a, store, input, start_epoch, rtsp, fps, width,
                               touched, {}, nullptr, nullptr, &scene_store);
        bundle_path = export_agent_bundle(a, store, bo);
        artifacts.push_back(bundle_path);
        extra.obj["events"] = mk_num(static_cast<double>(n));
    } else {
        ok = false;
        error = "未实现的任务类型";
    }

    Json r = mk_result(ok, op, bundle_path, artifacts, question,
                       now_epoch() - t0, a.out_dir, error, extra);
    std::string out = json_stringify(r, -1);
    write_text(result_path, out + "\n");
    return out;
}

}  // namespace xc
