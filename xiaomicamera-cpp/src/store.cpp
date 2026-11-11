#include "store.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <sstream>

#include "scene.h"

namespace fs = std::filesystem;
namespace xc {

// 事件时间 -> 场景字母（日报/索引/周报共用；无场景数据时返回空）
static std::vector<SceneGroup> scene_groups_cached(const std::string& out_dir) {
    SceneOptions opt;
    return load_scene_timeline(out_dir, opt).groups;
}

static std::string num(double v, int digits = 4) {
    char b[64];
    std::snprintf(b, sizeof(b), "%.*f", digits, v);
    return b;
}
static std::string num0(double v) {
    char b[64];
    std::snprintf(b, sizeof(b), "%.0f", v);
    return b;
}

EventStore::EventStore(StoreOptions opt) : opt_(std::move(opt)) {
    make_dirs(events_dir());
    make_dirs(reports_dir());
    make_dirs(join_path(join_path(opt_.out_dir, "data"), "folderwatch"));
    load_state();
}
std::string EventStore::events_dir() const {
    return join_path(join_path(opt_.out_dir, "data"), "events");
}
std::string EventStore::reports_dir() const {
    return join_path(opt_.out_dir, "reports");
}
std::string EventStore::event_path(const std::string& day) const {
    return join_path(events_dir(), day + ".jsonl");
}

std::string EventStore::event_json(const MotionEvent& ev) {
    std::ostringstream o;
    o << "{"
      << "\"date\":" << json_quote(fmt_day(ev.start)) << ","
      << "\"start\":" << json_quote(fmt_iso(ev.start)) << ","
      << "\"end\":" << json_quote(fmt_iso(ev.end)) << ","
      << "\"start_hms\":" << json_quote(fmt_hms(ev.start)) << ","
      << "\"end_hms\":" << json_quote(fmt_hms(ev.end)) << ","
      << "\"duration_sec\":" << num(ev.duration(), 1) << ","
      << "\"samples\":" << ev.samples << ","
      << "\"mean_motion\":" << num(ev.motion_sum / std::max(1, ev.samples)) << ","
      << "\"peak_motion\":" << num(ev.peak) << ","
      << "\"zone\":" << json_quote(ev.zone()) << ","
      << "\"zones\":{";
    bool first = true;
    for (const auto& kv : ev.zones) {
        if (!first) o << ",";
        first = false;
        o << json_quote(kv.first) << ":" << kv.second;
    }
    o << "},\"labels\":[\"motion\"],\"motion_dir\":\"无\",\"mean_flow\":0,"
      << "\"blur\":0,\"bbox\":[0,0,1,1],\"centroid_path\":[";
    first = true;
    for (const auto& c : ev.centroids) {
        if (!first) o << ",";
        first = false;
        o << "[" << num(c[0], 1) << "," << num(c[1], 4) << "," << num(c[2], 4) << "]";
    }
    o << "],\"clip\":null,\"keyframes\":[],"
      << "\"truncated\":" << (ev.truncated ? "true" : "false") << ","
      << "\"source\":" << json_quote(ev.source) << ","
      << "\"clip_offset_sec\":" << num(ev.clip_offset_start, 1) << "}";
    return o.str();
}
Json EventStore::json_to_event(const std::string& line) { return parse_json(line); }

void EventStore::append(const MotionEvent& ev) {
    std::lock_guard<std::recursive_mutex> lk(mtx_);
    if (ev.samples <= 0) return;
    write_text(event_path(fmt_day(ev.start)), event_json(ev) + "\n", true);
}

std::vector<std::string> EventStore::all_days() const {
    std::lock_guard<std::recursive_mutex> lk(mtx_);
    std::vector<std::string> out;
    std::error_code ec;
    for (fs::directory_iterator it(fs::u8path(events_dir()), ec), end; !ec && it != end;
         it.increment(ec)) {
        std::string name = base_name(it->path().u8string());
        if (ends_with(name, ".jsonl")) out.push_back(name.substr(0, name.size() - 6));
    }
    std::sort(out.begin(), out.end());
    return out;
}

std::vector<std::string> EventStore::remove_source(const std::string& source) {
    std::lock_guard<std::recursive_mutex> lk(mtx_);
    std::vector<std::string> touched;
    if (source.empty()) return touched;
    for (const std::string& day : all_days()) {
        std::string p = event_path(day);
        std::string text;
        if (!read_text(p, text)) continue;
        std::istringstream in(text);
        std::ostringstream kept;
        std::string line;
        bool changed = false;
        while (std::getline(in, line)) {
            if (trim(line).empty()) continue;
            Json j = parse_json(line);
            const Json* s = j.get("source");
            if (s && s->as_string() == source) { changed = true; continue; }
            kept << line << "\n";
        }
        if (changed) {
            write_text(p, kept.str());
            touched.push_back(day);
        }
    }
    return touched;
}

std::vector<Json> EventStore::load_day(const std::string& day) const {
    std::lock_guard<std::recursive_mutex> lk(mtx_);
    std::vector<Json> out;
    std::string text;
    if (!read_text(event_path(day), text)) return out;
    std::istringstream in(text);
    std::string line;
    while (std::getline(in, line)) {
        if (trim(line).empty()) continue;
        Json j = parse_json(line);
        if (j.kind == Json::Kind::Obj && !j.obj.empty()) out.push_back(j);
    }
    std::sort(out.begin(), out.end(), [](const Json& a, const Json& b) {
        const Json* x = a.get("start");
        const Json* y = b.get("start");
        return (x ? x->as_string() : "") < (y ? y->as_string() : "");
    });
    return out;
}

void EventStore::write_report(const std::string& day) {
    std::lock_guard<std::recursive_mutex> lk(mtx_);
    std::vector<Json> events = load_day(day);
    auto scene_groups = scene_groups_cached(opt_.out_dir);
    double total = 0, peak = 0;
    int samples = 0;
    std::array<int, 24> buckets{};
    for (const Json& e : events) {
        const Json* d = e.get("duration_sec");
        const Json* p = e.get("peak_motion");
        const Json* s = e.get("samples");
        const Json* st = e.get("start");
        double dur = d ? d->as_num(0) : 0;
        total += dur;
        if (p) peak = std::max(peak, p->as_num(0));
        if (s) samples += static_cast<int>(s->as_num(0));
        if (st) {
            const std::string& v = st->as_string();
            int h = (v.size() >= 13) ? std::atoi(v.substr(11, 2).c_str()) : 0;
            if (h >= 0 && h < 24) buckets[static_cast<size_t>(h)] += static_cast<int>(dur + 0.5);
        }
    }
    int max_bucket = 1;
    for (int v : buckets) max_bucket = std::max(max_bucket, v);
    int busiest = 0;
    for (int i = 0; i < 24; ++i) if (buckets[i] > buckets[busiest]) busiest = i;

    std::ostringstream h;
    h << "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
      << "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
      << "<title>活动日报 " << day << "</title><style>"
      << "body{margin:0;background:#0f1419;color:#e6edf3;font:14px/1.6 -apple-system,"
         "Segoe UI,Microsoft YaHei,sans-serif;padding:28px}"
      << ".wrap{max-width:960px;margin:0 auto}h1{font-size:22px;margin:0 0 4px}"
      << ".sub{color:#8b949e;margin-bottom:22px}"
      << ".cards{display:flex;gap:12px;flex-wrap:wrap;margin-bottom:24px}"
      << ".card{background:#161b22;border:1px solid #30363d;border-radius:10px;padding:14px 18px;min-width:130px}"
      << ".card b{display:block;font-size:24px;color:#58a6ff;font-weight:600}"
      << ".card span{color:#8b949e;font-size:12px}"
      << "h2{font-size:15px;margin:26px 0 10px;color:#c9d1d9}"
      << ".bars{display:flex;align-items:flex-end;gap:3px;height:110px;background:#161b22;"
         "border:1px solid #30363d;border-radius:10px;padding:10px}"
      << ".bar{flex:1;background:linear-gradient(#58a6ff,#1f6feb);border-radius:3px 3px 0 0;min-height:2px}"
      << ".hours{display:flex;gap:3px;color:#6e7681;font-size:10px;padding:4px 10px}"
      << ".hours span{flex:1;text-align:center}"
      << "table{width:100%;border-collapse:collapse;background:#161b22;border:1px solid #30363d;border-radius:10px;overflow:hidden}"
      << "th,td{padding:9px 12px;text-align:left;border-bottom:1px solid #21262d;font-size:13px}"
      << "th{color:#8b949e;font-weight:500;background:#1c2128}"
      << "tr:last-child td{border-bottom:none}.tag{color:#3fb950}"
      << ".empty{color:#6e7681;padding:18px}"
      << "</style></head><body><div class=\"wrap\">"
      << "<h1>活动日报 · " << day << "</h1>"
      << "<div class=\"sub\">xiaomicamera-cpp · 本地分析 · 数据不上传</div>"
      << "<div class=\"cards\">"
      << "<div class=\"card\"><b>" << events.size() << "</b><span>事件数</span></div>"
      << "<div class=\"card\"><b>" << fmt_clock(total) << "</b><span>活动总时长</span></div>"
      << "<div class=\"card\"><b>" << num(peak, 3) << "</b><span>峰值运动量</span></div>"
      << "<div class=\"card\"><b>" << samples << "</b><span>分析帧数</span></div>"
      << "<div class=\"card\"><b>" << (busiest < 10 ? "0" : "") << busiest << ":00</b><span>最活跃时段</span></div>"
      << "</div><h2>24 小时分布</h2><div class=\"bars\">";
    for (int v : buckets) {
        int pct = static_cast<int>(std::round(100.0 * v / max_bucket));
        h << "<div class=\"bar\" style=\"height:" << std::max(2, pct) << "%\" title=\"" << v << "s\"></div>";
    }
    h << "</div><div class=\"hours\">";
    for (int i = 0; i < 24; ++i) h << "<span>" << (i % 3 == 0 ? std::to_string(i) : "") << "</span>";
    h << "</div><h2>事件明细</h2>";
    if (events.empty()) {
        h << "<div class=\"empty\">这一天没有记录到运动事件。</div>";
    } else {
        h << "<table><tr><th>开始</th><th>结束</th><th>时长</th><th>区域</th>"
             "<th>场景</th><th>峰值</th><th>均动</th><th>帧数</th><th>来源</th></tr>";
        for (const Json& e : events) {
            auto gs = [&](const char* k) -> std::string {
                const Json* p = e.get(k);
                return p ? p->as_string() : "";
            };
            auto gn = [&](const char* k) -> double {
                const Json* p = e.get(k);
                return p ? p->as_num(0) : 0;
            };
            std::string src = gs("source");
            if (src.empty()) src = "实时流";
            else src = base_name(src);
            std::string sc = scene_label_at(scene_groups, parse_iso_epoch(gs("start")));
            h << "<tr><td>" << gs("start_hms") << "</td><td>" << gs("end_hms")
              << "</td><td>" << fmt_clock(gn("duration_sec")) << "</td>"
              << "<td class=\"tag\">" << gs("zone") << "</td>"
              << "<td>" << (sc.empty() ? "—" : sc) << "</td><td>" << num(gn("peak_motion"), 3)
              << "</td><td>" << num(gn("mean_motion"), 3)
              << "</td><td>" << num0(gn("samples")) << "</td><td>" << src << "</td></tr>";
        }
        h << "</table>";
    }
    h << "</div></body></html>";
    write_text(join_path(reports_dir(), "report_" + day + ".html"), h.str());
}

void EventStore::write_index(const std::string& day) {
    std::lock_guard<std::recursive_mutex> lk(mtx_);
    std::vector<Json> events = load_day(day);
    auto scene_groups = scene_groups_cached(opt_.out_dir);
    std::ostringstream o;
    o << "# 回看索引 " << day << "\n\n"
      << "事件 ↔ 源录像 ↔ 文件内秒数。源文件只读，不改名不删除。\n\n"
      << "| 时间 | 时长 | 区域 | 场景 | 源录像 | 文件内秒数 |\n"
      << "|---|---|---|---|---|---|\n";
    for (const Json& e : events) {
        auto gs = [&](const char* k) -> std::string {
            const Json* p = e.get(k);
            return p ? p->as_string() : "";
        };
        auto gn = [&](const char* k) -> double {
            const Json* p = e.get(k);
            return p ? p->as_num(0) : 0;
        };
        std::string src = gs("source");
        std::string sc = scene_label_at(scene_groups, parse_iso_epoch(gs("start")));
        o << "| " << gs("start_hms") << "–" << gs("end_hms") << " | "
          << fmt_clock(gn("duration_sec")) << " | " << gs("zone") << " | "
          << (sc.empty() ? "—" : sc) << " | "
          << (src.empty() ? "实时流" : base_name(src)) << " | "
          << num(gn("clip_offset_sec"), 1) << "s |\n";
    }
    if (events.empty()) o << "| — | — | — | — | 无事件 | — |\n";
    write_text(join_path(reports_dir(), "index_" + day + ".md"), o.str());
}

void EventStore::write_week_report(int days) {
    std::lock_guard<std::recursive_mutex> lk(mtx_);
    if (days <= 0) days = 7;
    auto scene_groups = scene_groups_cached(opt_.out_dir);
    std::ostringstream h;
    h << "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
      << "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
      << "<title>周报 · 近 " << days << " 天</title><style>"
      << "body{margin:0;background:#0f1419;color:#e6edf3;font:14px/1.6 -apple-system,"
         "Segoe UI,Microsoft YaHei,sans-serif;padding:28px}"
      << ".wrap{max-width:960px;margin:0 auto}h1{font-size:22px;margin:0 0 4px}"
      << ".sub{color:#8b949e;margin-bottom:22px}"
      << ".cards{display:flex;gap:12px;flex-wrap:wrap;margin-bottom:24px}"
      << ".card{background:#161b22;border:1px solid #30363d;border-radius:10px;padding:14px 18px;min-width:130px}"
      << ".card b{display:block;font-size:24px;color:#58a6ff;font-weight:600}"
      << ".card span{color:#8b949e;font-size:12px}"
      << "h2{font-size:15px;margin:26px 0 10px;color:#c9d1d9}"
      << "table{width:100%;border-collapse:collapse;background:#161b22;border:1px solid #30363d;border-radius:10px;overflow:hidden}"
      << "th,td{padding:9px 12px;text-align:left;border-bottom:1px solid #21262d;font-size:13px}"
      << "th{color:#8b949e;font-weight:500;background:#1c2128}"
      << "tr:last-child td{border-bottom:none}.tag{color:#3fb950}"
      << ".empty{color:#6e7681;padding:18px}</style></head><body><div class=\"wrap\">"
      << "<h1>周报 · 近 " << days << " 天</h1>"
      << "<div class=\"sub\">xiaomicamera-cpp · 本地分析 · 数据不上传</div>";

    int total_events = 0;
    double total_sec = 0, peak = 0;
    std::map<std::string, double> per_day;
    std::vector<std::pair<std::string, std::vector<Json>>> by_day;
    for (int k = days - 1; k >= 0; --k) {
        std::string day = fmt_day(now_epoch() - k * 86400.0);
        std::vector<Json> evs = load_day(day);
        if (evs.empty()) continue;
        by_day.emplace_back(day, evs);
        per_day[day] = 0;
        for (const Json& e : evs) {
            double d = e.get("duration_sec") ? e.get("duration_sec")->as_num(0) : 0;
            double p = e.get("peak_motion") ? e.get("peak_motion")->as_num(0) : 0;
            total_sec += d; peak = std::max(peak, p);
            per_day[day] += d; ++total_events;
        }
    }
    int max_day = 1;
    for (auto& kv : per_day) max_day = std::max(max_day, static_cast<int>(kv.second + 0.5));

    h << "<div class=\"cards\">"
      << "<div class=\"card\"><b>" << total_events << "</b><span>事件数</span></div>"
      << "<div class=\"card\"><b>" << fmt_clock(total_sec) << "</b><span>活动总时长</span></div>"
      << "<div class=\"card\"><b>" << num(peak, 3) << "</b><span>峰值运动量</span></div>"
      << "</div><h2>每日活动时长</h2><div class=\"bars\">";
    for (auto& kv : per_day) {
        int pct = static_cast<int>(std::round(100.0 * kv.second / max_day));
        h << "<div class=\"bar\" style=\"height:" << std::max(2, pct) << "%\" title=\""
          << kv.first << " " << kv.second << "s\"></div>";
    }
    h << "</div><div class=\"hours\">";
    for (auto& kv : per_day) h << "<span>" << kv.first.substr(5) << "</span>";
    h << "</div><h2>事件明细</h2>";
    if (by_day.empty()) {
        h << "<div class=\"empty\">最近 " << days << " 天没有记录到运动事件。</div>";
    } else {
        h << "<table><tr><th>日期</th><th>开始</th><th>结束</th><th>时长</th>"
             "<th>区域</th><th>场景</th><th>来源</th></tr>";
        for (auto& kv : by_day) {
            for (const Json& e : kv.second) {
                auto gs = [&](const char* k) -> std::string {
                    const Json* p = e.get(k); return p ? p->as_string() : "";
                };
                auto gn = [&](const char* k) -> double {
                    const Json* p = e.get(k); return p ? p->as_num(0) : 0;
                };
                std::string src = gs("source");
                std::string sc = scene_label_at(scene_groups, parse_iso_epoch(gs("start")));
                h << "<tr><td>" << kv.first << "</td><td>" << gs("start_hms") << "</td><td>"
                  << gs("end_hms") << "</td><td>" << fmt_clock(gn("duration_sec")) << "</td>"
                  << "<td class=\"tag\">" << gs("zone") << "</td>"
                  << "<td>" << (sc.empty() ? "—" : sc) << "</td><td>"
                  << (src.empty() ? "实时流" : base_name(src)) << "</td></tr>";
            }
        }
        h << "</table>";
    }
    h << "</div></body></html>";
    write_text(join_path(reports_dir(), "week_" + std::to_string(days) + ".html"), h.str());
}

void EventStore::load_state() {
    std::lock_guard<std::recursive_mutex> lk(mtx_);
    std::string p = join_path(join_path(join_path(opt_.out_dir, "data"), "folderwatch"),
                              "processed.json");
    std::string text;
    if (!read_text(p, text)) return;
    Json root = parse_json(text);
    if (root.kind == Json::Kind::Obj) state_ = root.obj;
}
void EventStore::flush_state() {
    std::lock_guard<std::recursive_mutex> lk(mtx_);
    std::ostringstream o;
    o << "{\n";
    bool first = true;
    for (const auto& kv : state_) {
        if (!first) o << ",\n";
        first = false;
        o << " " << json_quote(kv.first) << ": {";
        const Json& r = kv.second;
        bool f2 = true;
        for (const auto& field : r.obj) {
            if (!f2) o << ", ";
            f2 = false;
            o << json_quote(field.first) << ": ";
            switch (field.second.kind) {
                case Json::Kind::Str: o << json_quote(field.second.str); break;
                case Json::Kind::Num: o << num(field.second.num, 0); break;
                case Json::Kind::Bool: o << (field.second.b ? "true" : "false"); break;
                default: o << "null"; break;
            }
        }
        o << "}";
    }
    o << "\n}\n";
    std::string p = join_path(join_path(join_path(opt_.out_dir, "data"), "folderwatch"),
                              "processed.json");
    write_text(p, o.str());
}
bool EventStore::already(const std::string& key, int64_t size, int64_t signature) const {
    std::lock_guard<std::recursive_mutex> lk(mtx_);
    auto it = state_.find(key);
    if (it == state_.end()) return false;
    const Json* s = it->second.get("size");
    const Json* m = it->second.get("signature");
    return s && m && static_cast<int64_t>(s->as_num(-1)) == size &&
           static_cast<int64_t>(m->as_num(-1)) == signature;
}
void EventStore::mark(const std::string& key, int64_t size, int64_t signature,
              const std::string& source, int events) {
    std::lock_guard<std::recursive_mutex> lk(mtx_);
    Json r;
    r.kind = Json::Kind::Obj;
    Json s; s.kind = Json::Kind::Num; s.num = static_cast<double>(size);
    Json m; m.kind = Json::Kind::Num; m.num = static_cast<double>(signature);
    Json src; src.kind = Json::Kind::Str; src.str = source;
    Json n; n.kind = Json::Kind::Num; n.num = static_cast<double>(events);
    r.obj["size"] = s;
    r.obj["signature"] = m;
    r.obj["source"] = src;
    r.obj["events"] = n;
    state_[key] = r;
}

}  // namespace xc
