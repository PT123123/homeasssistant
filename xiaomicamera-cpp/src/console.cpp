// 控制台路由实现：摄像头分析、HA 设备控制、回看。零第三方依赖。
#include "console.h"

#include <chrono>
#include <cmath>
#include <cstdlib>
#include <fstream>
#include <sstream>

#include "agentio.h"
#include "dashboard.h"
#include "ha_discover.h"
#include "ha_rest.h"
#include "util.h"

#ifdef _WIN32
#include <windows.h>
#include <shellapi.h>
#pragma comment(lib, "shell32.lib")
#endif

namespace xc {

// ---- 小工具：构造 Json 字面量 ----
static Json jstr(const std::string& s) { Json j; j.kind = Json::Kind::Str; j.str = s; return j; }
static Json jnum(double v) {
    Json j; j.kind = Json::Kind::Num; j.num = v;
    char b[32]; std::snprintf(b, sizeof(b), "%g", v); j.str = b;
    return j;
}
static Json jbool(bool v) { Json j; j.kind = Json::Kind::Bool; j.b = v; return j; }

static Json norm_ev(const Json& e) {
    Json o; o.kind = Json::Kind::Obj;
    auto g = [&](const std::string& k) -> Json {
        const Json* p = e.get(k); return p ? *p : Json();
    };
    o.obj["start"] = g("start");
    o.obj["start_hms"] = g("start_hms");
    o.obj["end_hms"] = g("end_hms");
    o.obj["seconds"] = g("duration_sec");
    o.obj["zone"] = g("zone");
    o.obj["peak"] = g("peak_motion");
    o.obj["samples"] = g("samples");
    o.obj["source"] = g("source");
    o.obj["clip_offset_sec"] = g("clip_offset_sec");
    return o;
}

static Job* find_job(ConsoleContext& ctx, const std::string& id) {
    auto it = ctx.jobs.find(id);
    return it == ctx.jobs.end() ? nullptr : &it->second;
}

static double cfg_fps(const AppOptions& a) {
    return a.fps_override > 0 ? a.fps_override : a.cfg.num("camera", "sample_fps", 2.0);
}
static int cfg_width(const AppOptions& a) {
    return a.width_override > 0 ? a.width_override : a.cfg.integer("analysis", "cpp_width", 160);
}

// 把原始 HA state 简化为仪表盘需要的字段
static Json simplify_state(const Json& s) {
    Json o; o.kind = Json::Kind::Obj;
    std::string eid = s.get("entity_id") ? s.get("entity_id")->as_string() : "";
    o.obj["entity_id"] = jstr(eid);
    o.obj["state"] = jstr(s.get("state") ? s.get("state")->as_string() : "");
    std::string domain = eid.substr(0, eid.find('.'));
    o.obj["domain"] = jstr(domain);
    const Json* attrs = s.get("attributes");
    std::string name = eid;
    if (attrs && attrs->get("friendly_name")) name = attrs->get("friendly_name")->as_string();
    o.obj["name"] = jstr(name);
    if (attrs) {
        if (const Json* b = attrs->get("brightness"))
            o.obj["brightness_pct"] = jnum(std::round(b->as_num() / 255.0 * 100.0));
        if (const Json* c = attrs->get("color_temp")) o.obj["color_temp"] = jnum(c->as_num());
        if (const Json* t = attrs->get("current_temperature")) o.obj["current_temperature"] = jnum(t->as_num());
        // HA 里目标温度属性名是 temperature
        if (const Json* t = attrs->get("temperature")) o.obj["target_temperature"] = jnum(t->as_num());
        if (const Json* m = attrs->get("hvac_mode")) o.obj["hvac_mode"] = jstr(m->as_string());
    }
    return o;
}

// 用当前 ctx.ha 配置尝试连接 HA（/api/ha/connect 与启动自动预置共用）
bool ha_try_connect(ConsoleContext& ctx) {
    std::string base, token;
    {
        std::lock_guard<std::mutex> lk(ctx.mtx);
        base = ctx.ha.base; token = ctx.ha.token;
    }
    if (base.empty() || token.empty()) return false;
    std::string body; int status = 0;
    bool ok = ha_rest_get(base, token, "/api/states", body, status);
    std::lock_guard<std::mutex> lk(ctx.mtx);
    if (ok) {
        ctx.ha.states = parse_json(body).arr;
        ctx.ha.connected = true;
        ctx.ha.error.clear();
        ctx.ha.ts = now_epoch();
    } else {
        ctx.ha.connected = false;
        ctx.ha.error = "HTTP " + std::to_string(status);
    }
    return ok;
}

void console_autopreset(ConsoleContext& ctx) {
    // 后台预置线程：不阻塞控制台启动。
    // 1) 已配置 base+token → 直接自动连接；
    // 2) base 为空且 auto_discover → 扫局域网找 HA，找到后写回 config.toml 并连接。
    bool auto_disc;
    {
        std::lock_guard<std::mutex> lk(ctx.mtx);
        auto_disc = ctx.auto_discover;
    }
    std::thread([&ctx, auto_disc]() {
        {
            std::lock_guard<std::mutex> lk(ctx.mtx);
            if (!ctx.ha.base.empty() && !ctx.ha.token.empty()) {
                ha_try_connect(ctx);   // 已预置好，启动即连
                return;
            }
        }
        if (!auto_disc) return;
        std::vector<HaCandidate> cands = ha_discover_lan();
        if (cands.empty()) return;
        std::string base = cands[0].base;
        {
            std::lock_guard<std::mutex> lk(ctx.mtx);
            ctx.ha.base = base;
            ctx.discovered = true;
        }
        toml_set_value(ctx.a.config_path, "ha_control", "base", "\"" + base + "\"");
        ha_try_connect(ctx);   // token 已预置就直接连上；没 token 也不报错
    }).detach();
}

void register_console_routes(WebServer& s, ConsoleContext& ctx) {
    // 注意："/" 路由放在最后注册（前缀匹配时它被当作最末回退），否则会吞掉所有 /api/*

    // 状态
    s.route("/api/status", [&ctx](const HttpRequest&) -> HttpResponse {
        Json st; st.kind = Json::Kind::Obj;
        st.obj["version"] = jstr("0.1.0");
        st.obj["out_dir"] = jstr(ctx.a.out_dir);
        st.obj["camera_name"] = jstr(ctx.a.cfg.str("camera", "name", "livingroom"));
        st.obj["fps"] = jnum(cfg_fps(ctx.a));
        st.obj["width"] = jnum(cfg_width(ctx.a));
        Json ha; ha.kind = Json::Kind::Obj;
        Json rt; rt.kind = Json::Kind::Obj;
        {
            std::lock_guard<std::mutex> lk(ctx.mtx);
            ha.obj["connected"] = jbool(ctx.ha.connected);
            ha.obj["entity_count"] = jnum((double)ctx.ha.states.size());
            ha.obj["device"] = jstr(ctx.ha.device);
            rt.obj["running"] = jbool(!ctx.realtime_stop.load() && ctx.realtime_thread.joinable());
            rt.obj["url"] = jstr(ctx.realtime_url);
            rt.obj["events"] = jnum((double)ctx.realtime_events);
        }
        st.obj["ha"] = ha;
        st.obj["realtime"] = rt;
        Json jobs; jobs.kind = Json::Kind::Arr;
        {
            std::lock_guard<std::mutex> lk(ctx.mtx);
            for (auto& kv : ctx.jobs) {
                Json jo; jo.kind = Json::Kind::Obj;
                jo.obj["id"] = jstr(kv.second.id);
                jo.obj["kind"] = jstr(kv.second.kind);
                jo.obj["status"] = jstr(kv.second.status);
                jo.obj["input"] = jstr(kv.second.input);
                jo.obj["events"] = jnum(kv.second.events);
                jobs.arr.push_back(jo);
            }
        }
        st.obj["jobs"] = jobs;
        return WebServer::json(json_stringify(st, -1));
    });

    // 可用日期
    s.route("/api/days", [&ctx](const HttpRequest&) -> HttpResponse {
        std::vector<std::string> days = ctx.store->all_days();
        Json arr; arr.kind = Json::Kind::Arr;
        for (const auto& d : days) arr.arr.push_back(jstr(d));
        Json out; out.kind = Json::Kind::Obj; out.obj["days"] = arr;
        return WebServer::json(json_stringify(out, -1));
    });

    // 事件列表
    s.route("/api/events", [&ctx](const HttpRequest& req) -> HttpResponse {
        std::string day = req.query.count("day") ? req.query.at("day") : fmt_day(now_epoch());
        std::vector<Json> rows = ctx.store->load_day(day);
        Json arr; arr.kind = Json::Kind::Arr;
        for (const auto& r : rows) arr.arr.push_back(norm_ev(r));
        Json out; out.kind = Json::Kind::Obj; out.obj["day"] = jstr(day); out.obj["events"] = arr;
        return WebServer::json(json_stringify(out, -1));
    });

    // 日报 HTML
    s.route("/api/report", [&ctx](const HttpRequest& req) -> HttpResponse {
        std::string day = req.query.count("day") ? req.query.at("day") : fmt_day(now_epoch());
        std::string p = join_path(ctx.store->reports_dir(), "report_" + day + ".html");
        std::string html;
        if (read_text(p, html)) return WebServer::html(html);
        return WebServer::json("{\"error\":\"no report for " + day + "\"}", 404);
    });

    // 回看索引 markdown
    s.route("/api/index", [&ctx](const HttpRequest& req) -> HttpResponse {
        std::string day = req.query.count("day") ? req.query.at("day") : fmt_day(now_epoch());
        std::string p = join_path(ctx.store->reports_dir(), "index_" + day + ".md");
        std::string md;
        if (read_text(p, md)) {
            HttpResponse r; r.code = 200; r.content_type = "text/plain; charset=utf-8"; r.body = md;
            return r;
        }
        return WebServer::json("{\"error\":\"no index for " + day + "\"}", 404);
    });

    // 周报 HTML
    s.route("/api/week", [&ctx](const HttpRequest& req) -> HttpResponse {
        int n = 7;
        if (req.query.count("n")) n = std::atoi(req.query.at("n").c_str());
        if (n <= 0) n = 7;
        std::string p = join_path(ctx.store->reports_dir(), "week_" + std::to_string(n) + ".html");
        std::string html;
        if (read_text(p, html)) return WebServer::html(html);
        return WebServer::json("{\"error\":\"no week report\"}", 404);
    });

    // 场景时间线完整报告 HTML
    s.route("/api/scene-report", [&ctx](const HttpRequest&) -> HttpResponse {
        std::string p = join_path(ctx.store->reports_dir(), "scenes.html");
        std::string html;
        if (read_text(p, html)) return WebServer::html(html);
        return WebServer::json("{\"error\":\"no scene report\"}", 404);
    });

    // ---- 分析任务 ----
    auto next_id = [&ctx](const std::string& kind) {
        int seq = ctx.job_seq.fetch_add(1) + 1;
        return kind + "-" + std::to_string(seq);
    };

    // ---- Agent 接口（契约见 AGENT_IO.md）----
    // GET /api/bundle?from=YYYY-MM-DD&to=YYYY-MM-DD → agent bundle JSON（同时写 out/agent/latest.json）
    s.route("/api/bundle", [&ctx](const HttpRequest& req) -> HttpResponse {
        BundleOptions bo;
        if (req.query.count("from")) bo.from_day = req.query.at("from");
        if (req.query.count("to")) bo.to_day = req.query.at("to");
        std::string p = export_agent_bundle(ctx.a, *ctx.store, bo);
        std::string text;
        if (!read_text(p, text)) return WebServer::json("{\"error\":\"bundle write failed\"}", 500);
        HttpResponse r; r.code = 200;
        r.content_type = "application/json; charset=utf-8";
        r.body = text;
        return r;
    });

    // GET /api/task-result?id=task-N → 该任务的结果 JSON
    // 必须注册在 /api/task 之前：路由按「最先匹配的前缀」分发，
    // 否则 /api/task 会把 /api/task-result 吞掉（前缀撞车）。
    s.route("/api/task-result", [&ctx](const HttpRequest& req) -> HttpResponse {
        if (!req.query.count("id")) return WebServer::json("{\"error\":\"missing id\"}", 400);
        std::string id = req.query.at("id");
        std::string p = join_path(join_path(ctx.a.out_dir, "agent"),
                                  "result_" + id + ".json");
        std::string text;
        if (!read_text(p, text)) return WebServer::json("{\"error\":\"not ready\"}", 404);
        HttpResponse r; r.code = 200;
        r.content_type = "application/json; charset=utf-8";
        r.body = text;
        return r;
    });

    // POST /api/task（body = xc-task/1.0 JSON）
    //   快任务（export/scene_report/week_report）同步执行并直接返回结果；
    //   分析任务在后台线程跑，返回 {"job_id","result_path"}，用 GET /api/task-result?id= 轮询。
    s.route("/api/task", [&ctx, next_id](const HttpRequest& req) -> HttpResponse {
        Json task = parse_json(req.body);
        std::string err;
        if (validate_task(task, err) != 0)
            return WebServer::json("{\"error\":" + json_quote(err) + "}", 400);
        std::string op = task.get("op") ? task.get("op")->as_string() : "";
        if (op == "analyze_folder" || op == "analyze_source") {
            std::string id = next_id("task");
            std::string result_path = join_path(join_path(ctx.a.out_dir, "agent"),
                                                "result_" + id + ".json");
            {
                std::lock_guard<std::mutex> lk(ctx.mtx);
                Job j; j.id = id; j.kind = "task"; j.input = op; j.status = "queued";
                j.started = now_epoch(); ctx.jobs[id] = j;
            }
            std::thread([&ctx, id, task, result_path]() {
                Job* j = find_job(ctx, id);
                if (j) j->status = "running";
                std::string result = run_task(ctx.a, task, result_path);
                (void)result;
                Job* fin = find_job(ctx, id);
                if (fin) { std::lock_guard<std::mutex> lk(ctx.mtx); fin->status = "done";
                           fin->message = result_path; fin->finished = now_epoch(); }
            }).detach();
            return WebServer::json("{\"job_id\":\"" + id + "\",\"result_path\":\"" +
                                   result_path + "\"}");
        }
        std::string result_path = join_path(join_path(ctx.a.out_dir, "agent"),
                                            "result_latest.json");
        std::string result = run_task(ctx.a, task, result_path);
        HttpResponse r; r.code = 200;
        r.content_type = "application/json; charset=utf-8";
        r.body = result;
        return r;
    });

    s.route("/api/analyze/source", [&ctx, next_id](const HttpRequest& req) -> HttpResponse {
        Json body = parse_json(req.body);
        const Json* in = body.get("input");
        if (!in || in->as_string().empty())
            return WebServer::json("{\"error\":\"missing input\"}", 400);
        std::string input = in->as_string();
        bool rtsp = starts_with(lower(input), "rtsp://");
        double fps = body.get("fps") ? body.get("fps")->as_num(0) : 0;
        int width = body.get("width") ? static_cast<int>(body.get("width")->as_num(0)) : 0;
        std::string preset = body.get("preset") ? body.get("preset")->as_string() : "";
        std::string id = next_id("source");
        {
            std::lock_guard<std::mutex> lk(ctx.mtx);
            Job j; j.id = id; j.kind = "source"; j.input = input; j.status = "queued";
            j.started = now_epoch();
            ctx.jobs[id] = j;
        }
        std::thread([&ctx, id, input, rtsp, fps, width, preset]() {
            Job* j = find_job(ctx, id);
            if (j) j->status = "running";
            std::vector<std::string> touched;
            AppOptions ja = ctx.a;
            apply_preset(ja, preset);
            int n = analyze_stream(ja, *ctx.store, input, now_epoch(), rtsp,
                                   fps > 0 ? fps : cfg_fps(ja), width > 0 ? width : cfg_width(ja),
                                   touched, [&](const MotionEvent&) {
                Job* j = find_job(ctx, id);
                if (j) { std::lock_guard<std::mutex> lk(ctx.mtx); j->events++; }
            }, nullptr, nullptr, ctx.scene_store);
            (void)n;
            Job* fin = find_job(ctx, id);
            if (fin) { std::lock_guard<std::mutex> lk(ctx.mtx); fin->status = "done";
                    fin->message = "源分析完成"; fin->finished = now_epoch(); }
        }).detach();
        return WebServer::json("{\"job_id\":\"" + id + "\"}");
    });

    s.route("/api/analyze/folder", [&ctx, next_id](const HttpRequest& req) -> HttpResponse {
        Json body = parse_json(req.body);
        const Json* d = body.get("dir");
        if (!d || d->as_string().empty())
            return WebServer::json("{\"error\":\"missing dir\"}", 400);
        std::string dir = d->as_string();
        bool force = body.get("force") ? body.get("force")->b : false;
        std::string preset = body.get("preset") ? body.get("preset")->as_string() : "";
        // 同一时刻只跑一个存量任务，避免对 store 的并发写
        {
            std::lock_guard<std::mutex> lk(ctx.mtx);
            for (auto& kv : ctx.jobs)
                if ((kv.second.kind == "folder" || kv.second.kind == "source") &&
                    kv.second.status == "running")
                    return WebServer::json("{\"error\":\"已有分析任务在运行\"}", 409);
        }
        std::string id = next_id("folder");
        {
            std::lock_guard<std::mutex> lk(ctx.mtx);
            Job j; j.id = id; j.kind = "folder"; j.input = dir; j.status = "queued";
            j.started = now_epoch(); ctx.jobs[id] = j;
        }
        std::thread([&ctx, id, dir, force, preset]() {
            Job* j = find_job(ctx, id);
            if (j) j->status = "running";
            std::vector<std::string> touched;
            AppOptions ja = ctx.a;
            apply_preset(ja, preset);
            int w = cfg_width(ja);
            int n = analyze_folder(ja, *ctx.store, dir, force, w, touched,
                                   [&](const std::string& line) {
                Job* j = find_job(ctx, id);
                if (j) { std::lock_guard<std::mutex> lk(ctx.mtx); j->log.push_back(line);
                        if (j->log.size() > 200) j->log.erase(j->log.begin()); }
            }, ctx.scene_store);
            (void)n;
            Job* fin = find_job(ctx, id);
            if (fin) { std::lock_guard<std::mutex> lk(ctx.mtx); fin->status = "done";
                    fin->message = "处理 " + std::to_string(n) + " 个文件"; fin->finished = now_epoch(); }
        }).detach();
        return WebServer::json("{\"job_id\":\"" + id + "\"}");
    });

    // 实时采集
    s.route("/api/realtime/start", [&ctx, next_id](const HttpRequest& req) -> HttpResponse {
        Json body = parse_json(req.body);
        const Json* u = body.get("url");
        if (!u || u->as_string().empty())
            return WebServer::json("{\"error\":\"missing url\"}", 400);
        std::string url = u->as_string();
        double fps = body.get("fps") ? body.get("fps")->as_num(0) : 0;
        int width = body.get("width") ? static_cast<int>(body.get("width")->as_num(0)) : 0;
        std::string preset = body.get("preset") ? body.get("preset")->as_string() : "";
        // 先停掉旧的
        ctx.realtime_stop.store(true);
        if (ctx.realtime_thread.joinable()) ctx.realtime_thread.join();
        ctx.realtime_stop.store(false);
        ctx.realtime_url = url;
        ctx.realtime_events = 0;
        std::string id = next_id("realtime");
        {
            std::lock_guard<std::mutex> lk(ctx.mtx);
            Job j; j.id = id; j.kind = "realtime"; j.input = url; j.status = "running";
            j.started = now_epoch(); ctx.jobs[id] = j;
        }
        ctx.realtime_thread = std::thread([&ctx, url, fps, width, id, preset]() {
            double delay = ctx.a.cfg.num("capture", "reconnect_delay_sec", 5);
            while (!ctx.realtime_stop.load()) {
                std::vector<std::string> touched;
                AppOptions ja = ctx.a;
                apply_preset(ja, preset);
                analyze_stream(ja, *ctx.store, url, now_epoch(), true,
                               fps > 0 ? fps : cfg_fps(ja), width > 0 ? width : cfg_width(ja),
                               touched, [&](const MotionEvent&) {
                    ctx.realtime_events++;
                }, &ctx.realtime_stop, nullptr, ctx.scene_store);
                if (ctx.realtime_stop.load()) break;
                for (int i = 0; i < static_cast<int>(delay * 10) && !ctx.realtime_stop.load(); ++i)
                    std::this_thread::sleep_for(std::chrono::milliseconds(100));
            }
            Job* j = find_job(ctx, id);
            if (j) { std::lock_guard<std::mutex> lk(ctx.mtx); j->status = "done"; j->finished = now_epoch(); }
        });
        return WebServer::json("{\"job_id\":\"" + id + "\",\"status\":\"running\"}");
    });

    s.route("/api/realtime/stop", [&ctx](const HttpRequest&) -> HttpResponse {
        ctx.realtime_stop.store(true);
        if (ctx.realtime_thread.joinable()) ctx.realtime_thread.join();
        return WebServer::json("{\"status\":\"stopped\"}");
    });

    s.route("/api/jobs", [&ctx](const HttpRequest&) -> HttpResponse {
        Json arr; arr.kind = Json::Kind::Arr;
        {
            std::lock_guard<std::mutex> lk(ctx.mtx);
            for (auto& kv : ctx.jobs) {
                Json jo; jo.kind = Json::Kind::Obj;
                jo.obj["id"] = jstr(kv.second.id);
                jo.obj["kind"] = jstr(kv.second.kind);
                jo.obj["status"] = jstr(kv.second.status);
                jo.obj["input"] = jstr(kv.second.input);
                jo.obj["events"] = jnum(kv.second.events);
                jo.obj["message"] = jstr(kv.second.message);
                Json lg; lg.kind = Json::Kind::Arr;
                size_t start = kv.second.log.size() > 50 ? kv.second.log.size() - 50 : 0;
                for (size_t i = start; i < kv.second.log.size(); ++i) lg.arr.push_back(jstr(kv.second.log[i]));
                jo.obj["log"] = lg;
                arr.arr.push_back(jo);
            }
        }
        Json out; out.kind = Json::Kind::Obj; out.obj["jobs"] = arr;
        return WebServer::json(json_stringify(out, -1));
    });

    // 场景时间线（时序聚类结果，见 scene.h）
    s.route("/api/scenes", [&ctx](const HttpRequest&) -> HttpResponse {
        SceneOptions opt = make_scene_options(ctx.a.cfg);
        SceneTimeline tl = load_scene_timeline(ctx.a.out_dir, opt);
        Json arr; arr.kind = Json::Kind::Arr;
        for (const SceneGroup& g : tl.groups) {
            Json jo; jo.kind = Json::Kind::Obj;
            jo.obj["label"] = jstr(g.label);
            jo.obj["start"] = jstr(fmt_iso(g.start));
            jo.obj["end"] = jstr(fmt_iso(g.end));
            jo.obj["duration_sec"] = jnum(g.end - g.start);
            jo.obj["segments"] = jnum(static_cast<double>(g.member_idx.size()));
            std::map<std::string, int> files;
            for (size_t idx : g.member_idx)
                if (!tl.segs[idx].source.empty()) files[tl.segs[idx].source]++;
            jo.obj["files"] = jnum(static_cast<double>(files.size()));
            arr.arr.push_back(jo);
        }
        Json out; out.kind = Json::Kind::Obj;
        out.obj["scenes"] = arr;
        out.obj["count"] = jnum(static_cast<double>(tl.groups.size()));
        return WebServer::json(json_stringify(out, -1));
    });

    // ---- 预置配置（读写 config.toml，填一次永久记住）----
    s.route("/api/config", [&ctx](const HttpRequest& req) -> HttpResponse {
        if (req.method == "POST") {
            Json body = parse_json(req.body);
            std::string path = ctx.a.config_path;
            auto set_str = [&](const char* key, const std::string& v,
                               const std::string& section, const std::string& old) {
                if (v == old) return;
                toml_set_value(path, section, key, "\"" + v + "\"");
            };
            std::lock_guard<std::mutex> lk(ctx.mtx);
            if (body.get("rtsp")) {
                std::string v = body.get("rtsp")->as_string();
                set_str("rtsp", v, "camera", ctx.a.cfg.str("camera", "rtsp", ""));
            }
            if (body.get("folder_dir")) {
                std::string v = body.get("folder_dir")->as_string();
                set_str("dir", v, "folder", ctx.a.cfg.str("folder", "dir", ""));
            }
            if (body.get("webhook_url")) {
                std::string v = body.get("webhook_url")->as_string();
                set_str("url", v, "ha", ctx.a.ha.url);
            }
            if (body.get("control_base")) {
                std::string v = body.get("control_base")->as_string();
                if (v != ctx.ha.base) {
                    toml_set_value(path, "ha_control", "base", "\"" + v + "\"");
                    ctx.ha.base = v;
                }
            }
            if (body.get("control_token")) {
                std::string v = body.get("control_token")->as_string();
                if (v != ctx.ha.token) {
                    toml_set_value(path, "ha_control", "token", "\"" + v + "\"");
                    ctx.ha.token = v;
                }
            }
            if (body.get("webhook_device")) {
                std::string v = body.get("webhook_device")->as_string();
                if (v != ctx.a.ha.device) {
                    toml_set_value(path, "ha", "device", "\"" + v + "\"");
                    ctx.a.ha.device = v;
                }
            }
            // 更新后重读配置文件，让分析线程拿到新值
            ctx.a.cfg.load(path);
        }
        Json o; o.kind = Json::Kind::Obj;
        {
            std::lock_guard<std::mutex> lk(ctx.mtx);
            o.obj["camera_name"] = jstr(ctx.a.cfg.str("camera", "name", "livingroom"));
            o.obj["rtsp"] = jstr(ctx.a.cfg.str("camera", "rtsp", ""));
            o.obj["folder_dir"] = jstr(ctx.a.cfg.str("folder", "dir", ""));
            o.obj["webhook_url"] = jstr(ctx.a.ha.url);
            o.obj["webhook_enabled"] = jbool(ctx.a.ha.enabled);
            o.obj["webhook_device"] = jstr(ctx.a.ha.device);
            o.obj["control_base"] = jstr(ctx.ha.base);
            o.obj["control_token"] = jstr(ctx.ha.token);
            o.obj["control_device"] = jstr(ctx.ha.device);
            o.obj["auto_discover"] = jbool(ctx.auto_discover);
            o.obj["discovered"] = jbool(ctx.discovered);
        }
        return WebServer::json(json_stringify(o, -1));
    });

    // ---- HA 局域网自动发现（不写死 IP，扫描本机所在子网）----
    s.route("/api/ha/discover", [&ctx](const HttpRequest& req) -> HttpResponse {
        Json body = parse_json(req.body);
        // apply: 把发现的地址写回配置并立即连接
        if (const Json* ap = body.get("apply")) {
            std::string base = ap->as_string();
            if (!base.empty() && base.rfind("http", 0) == 0) {
                {
                    std::lock_guard<std::mutex> lk(ctx.mtx);
                    ctx.ha.base = base;
                    ctx.discovered = false;
                }
                toml_set_value(ctx.a.config_path, "ha_control", "base", "\"" + base + "\"");
                bool ok = ha_try_connect(ctx);
                Json out; out.kind = Json::Kind::Obj;
                out.obj["ok"] = jbool(ok);
                out.obj["base"] = jstr(base);
                std::lock_guard<std::mutex> lk(ctx.mtx);
                out.obj["connected"] = jbool(ctx.ha.connected);
                if (!ctx.ha.error.empty()) out.obj["error"] = jstr(ctx.ha.error);
                return WebServer::json(json_stringify(out, -1), ok ? 200 : 502);
            }
        }
        // 纯扫描（耗时 1~2 秒，控制台前端用 loading 提示）
        std::vector<HaCandidate> cands = ha_discover_lan();
        Json arr; arr.kind = Json::Kind::Arr;
        for (const HaCandidate& c : cands) {
            Json j; j.kind = Json::Kind::Obj;
            j.obj["host"] = jstr(c.host);
            j.obj["port"] = jnum(c.port);
            j.obj["base"] = jstr(c.base);
            j.obj["hint"] = jstr(c.hint);
            arr.arr.push_back(j);
        }
        Json out; out.kind = Json::Kind::Obj;
        out.obj["ok"] = jbool(!cands.empty());
        out.obj["found"] = jnum((double)cands.size());
        out.obj["subnet"] = jstr(local_subnet_prefix());
        out.obj["candidates"] = arr;
        return WebServer::json(json_stringify(out, -1));
    });

    // ---- HA 配置 / 控制 ----
    s.route("/api/ha/config", [&ctx](const HttpRequest& req) -> HttpResponse {
        if (req.method == "POST") {
            Json body = parse_json(req.body);
            std::lock_guard<std::mutex> lk(ctx.mtx);
            if (body.get("url")) ctx.ha.base = body.get("url")->as_string();
            if (body.get("token")) ctx.ha.token = body.get("token")->as_string();
            if (body.get("device")) ctx.ha.device = body.get("device")->as_string();
            if (body.get("enabled")) ctx.ha.enabled = body.get("enabled")->b;
            if (body.get("dry_run")) ctx.ha.dry_run = body.get("dry_run")->b;
        }
        Json o; o.kind = Json::Kind::Obj;
        {
            std::lock_guard<std::mutex> lk(ctx.mtx);
            o.obj["base"] = jstr(ctx.ha.base);
            o.obj["token"] = jstr(ctx.ha.token);
            o.obj["device"] = jstr(ctx.ha.device);
            o.obj["enabled"] = jbool(ctx.ha.enabled);
            o.obj["dry_run"] = jbool(ctx.ha.dry_run);
            o.obj["connected"] = jbool(ctx.ha.connected);
        }
        return WebServer::json(json_stringify(o, -1));
    });

    s.route("/api/ha/connect", [&ctx](const HttpRequest&) -> HttpResponse {
        std::string base, token;
        {
            std::lock_guard<std::mutex> lk(ctx.mtx);
            base = ctx.ha.base; token = ctx.ha.token;
        }
        if (base.empty() || token.empty())
            return WebServer::json("{\"ok\":false,\"error\":\"未配置 base 或 token（可在「预置配置」里填，会写进 config.toml 记住）\"}", 400);
        bool ok = ha_try_connect(ctx);
        Json out; out.kind = Json::Kind::Obj;
        std::lock_guard<std::mutex> lk(ctx.mtx);
        out.obj["ok"] = jbool(ok);
        out.obj["connected"] = jbool(ctx.ha.connected);
        if (ok) out.obj["count"] = jnum((double)ctx.ha.states.size());
        else out.obj["error"] = jstr(ctx.ha.error);
        return WebServer::json(json_stringify(out, -1), ok ? 200 : 502);
    });

    s.route("/api/ha/states", [&ctx](const HttpRequest&) -> HttpResponse {
        Json arr; arr.kind = Json::Kind::Arr;
        {
            std::lock_guard<std::mutex> lk(ctx.mtx);
            for (const auto& s : ctx.ha.states) arr.arr.push_back(simplify_state(s));
        }
        Json out; out.kind = Json::Kind::Obj; out.obj["entities"] = arr;
        return WebServer::json(json_stringify(out, -1));
    });

    s.route("/api/ha/service", [&ctx](const HttpRequest& req) -> HttpResponse {
        Json body = parse_json(req.body);
        const Json* domain = body.get("domain");
        const Json* service = body.get("service");
        const Json* entity = body.get("entity_id");
        if (!domain || !service || !entity)
            return WebServer::json("{\"ok\":false,\"error\":\"missing domain/service/entity_id\"}", 400);
        std::string base, token;
        {
            std::lock_guard<std::mutex> lk(ctx.mtx);
            base = ctx.ha.base; token = ctx.ha.token;
        }
        // 构造调用体：entity_id 必填，其余字段来自 data
        Json call; call.kind = Json::Kind::Obj;
        call.obj["entity_id"] = jstr(entity->as_string());
        if (body.get("data") && body.get("data")->kind == Json::Kind::Obj)
            for (const auto& kv : body.get("data")->obj) call.obj[kv.first] = kv.second;
        std::string callbody = json_stringify(call, -1);
        std::string resp; int status = 0;
        bool ok = ha_rest_post(base, token,
                               "/api/services/" + domain->as_string() + "/" + service->as_string(),
                               callbody, resp, status);
        Json out; out.kind = Json::Kind::Obj;
        out.obj["ok"] = jbool(ok);
        out.obj["status"] = jnum(status);
        out.obj["body"] = jstr(resp);
        return WebServer::json(json_stringify(out, -1), ok ? 200 : 502);
    });

    // 首页（最后注册，作为回退路由）
    s.route("/", [&ctx](const HttpRequest&) -> HttpResponse {
        return WebServer::html(DASHBOARD_HTML);
    });
}

void open_browser(const std::string& url) {
#ifdef _WIN32
    ShellExecuteA(nullptr, "open", url.c_str(), nullptr, nullptr, SW_SHOWNORMAL);
#else
    std::string cmd = "xdg-open '" + url + "' >/dev/null 2>&1 || open '" + url + "' >/dev/null 2>&1";
    int rc = std::system(cmd.c_str());
    (void)rc;
#endif
}

}  // namespace xc
