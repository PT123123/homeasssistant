#include "scene.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <map>
#include <sstream>

namespace xc {

// 场景跨度可能是天/月/年级别，fmt_clock 的小时制不适合；>2 天就用「N 天」
static std::string fmt_span(double sec) {
    int days = static_cast<int>(sec / 86400.0 + 0.5);
    if (days >= 2) return std::to_string(days) + " 天";
    return fmt_clock(sec);
}

SceneOptions make_scene_options(const Config& cfg) {
    SceneOptions o;
    o.enabled = cfg.boolean("scene", "enabled", true);
    o.window_sec = cfg.num("scene", "window_sec", 10.0);
    o.match_corr = cfg.num("scene", "match_corr", 0.82);
    o.flicker_sec = cfg.num("scene", "flicker_sec", 30.0);
    o.flush_sec = cfg.num("scene", "flush_sec", 1800.0);
    o.ema_alpha = cfg.num("scene", "ema_alpha", 0.25);
    if (o.window_sec < 2) o.window_sec = 2;
    if (o.match_corr < 0.5) o.match_corr = 0.5;
    if (o.match_corr > 0.99) o.match_corr = 0.99;
    return o;
}

Sig sig_from_frame(const Frame& f) {
    Sig s{};
    s.fill(0);
    if (f.width <= 0 || f.height <= 0 ||
        f.gray.size() != static_cast<size_t>(f.width) * f.height) return s;
    std::array<double, 64> cnt{};
    cnt.fill(0);
    for (int y = 0; y < f.height; ++y) {
        int r = y * 8 / f.height;
        if (r > 7) r = 7;
        const uint8_t* row = f.gray.data() + static_cast<size_t>(y) * f.width;
        for (int x = 0; x < f.width; ++x) {
            int c = x * 8 / f.width;
            if (c > 7) c = 7;
            s[static_cast<size_t>(r) * 8 + c] += row[x];
            cnt[static_cast<size_t>(r) * 8 + c] += 1;
        }
    }
    for (int i = 0; i < 64; ++i)
        if (cnt[static_cast<size_t>(i)] > 0) s[static_cast<size_t>(i)] /= cnt[static_cast<size_t>(i)];
    return s;
}

double sig_corr(const Sig& a, const Sig& b) {
    double ma = 0, mb = 0;
    for (int i = 0; i < 64; ++i) { ma += a[i]; mb += b[i]; }
    ma /= 64; mb /= 64;
    double cov = 0, va = 0, vb = 0;
    for (int i = 0; i < 64; ++i) {
        double da = a[i] - ma, db = b[i] - mb;
        cov += da * db;
        va += da * da;
        vb += db * db;
    }
    if (va < 1e-9 || vb < 1e-9) return 0;  // 纯平画面没有结构信息
    return cov / std::sqrt(va * vb);
}

bool SceneWatcher::on_window(const Sig& w, double win_start, double epoch,
                             SceneSegment& closed) {
    if (!has_cur_) {
        first_ = w;
        ema_ = w;
        cur_ = SceneSegment{};
        cur_.start = win_start;
        cur_.source = source_;
        cur_.sig = w;
        has_cur_ = true;
        miss_ = 0;
        last_good_ = epoch;
        return false;
    }
    double c = std::max(sig_corr(w, first_), sig_corr(w, ema_));
    if (c >= opt_.match_corr) {
        for (int i = 0; i < 64; ++i)
            ema_[i] = ema_[i] * (1.0 - opt_.ema_alpha) + w[i] * opt_.ema_alpha;
        cur_.sig = ema_;
        last_good_ = epoch;
        miss_ = 0;
        return false;
    }
    if (miss_ == 0) first_miss_ = win_start;  // 第一个不匹配窗口：新场景回溯起点
    ++miss_;
    if (miss_ >= 2) {
        // 确认换场景：闭合当前段（到最后一个匹配窗口），从过渡窗口起点开新段
        closed = cur_;
        closed.end = last_good_;
        if (closed.end <= closed.start) closed.end = win_start;
        first_ = w;
        ema_ = w;
        cur_ = SceneSegment{};
        cur_.start = first_miss_;
        cur_.source = source_;
        cur_.sig = w;
        miss_ = 0;
        last_good_ = epoch;
        return true;
    }
    return false;
}

bool SceneWatcher::push(const Frame& f, SceneSegment& closed) {
    if (!opt_.enabled) return false;
    Sig s = sig_from_frame(f);
    for (int i = 0; i < 64; ++i) acc_[i] += s[static_cast<size_t>(i)];
    ++n_;
    last_epoch_ = f.epoch;
    if (win_start_ == 0) win_start_ = f.epoch;
    bool out = false;
    if (f.epoch - win_start_ >= opt_.window_sec) {
        Sig w = acc_;
        for (int i = 0; i < 64; ++i) w[static_cast<size_t>(i)] /= std::max(1, n_);
        out = on_window(w, win_start_, f.epoch, closed);
        acc_.fill(0);
        n_ = 0;
        win_start_ = f.epoch;
    }
    // 实时长段定期落地（重建时相邻同场景段会按相关性合并回去）
    if (!out && has_cur_ && opt_.flush_sec > 0 && f.epoch - cur_.start >= opt_.flush_sec) {
        closed = cur_;
        closed.end = f.epoch;
        cur_.start = f.epoch;
        out = true;
    }
    return out;
}

bool SceneWatcher::finish(SceneSegment& closed) {
    if (!has_cur_) return false;
    closed = cur_;
    closed.end = last_epoch_;
    has_cur_ = false;
    return closed.end > closed.start;
}

std::string scene_letter(int idx) {
    std::string s;
    if (idx < 0) idx = 0;
    ++idx;  // 转 1-based，方便进位
    while (idx > 0) {
        int rem = (idx - 1) % 26;
        s.insert(s.begin(), static_cast<char>('A' + rem));
        idx = (idx - 1 - rem) / 26;
    }
    return s;
}

SceneTimeline build_scenes(const std::vector<SceneSegment>& segs_in,
                           const SceneOptions& opt) {
    SceneTimeline tl;
    tl.segs = segs_in;
    std::sort(tl.segs.begin(), tl.segs.end(),
              [](const SceneSegment& a, const SceneSegment& b) { return a.start < b.start; });
    std::vector<SceneSegment>& segs = tl.segs;
    SceneGroup* cur = nullptr;
    for (size_t i = 0; i < segs.size(); ++i) {
        const SceneSegment& s = segs[i];
        if (cur) {
            double c = std::max(sig_corr(s.sig, cur->first), sig_corr(s.sig, cur->ema));
            if (c >= opt.match_corr) {
                cur->end = std::max(cur->end, s.end);
                for (int k = 0; k < 64; ++k)
                    cur->ema[k] = cur->ema[k] * (1.0 - opt.ema_alpha) + s.sig[k] * opt.ema_alpha;
                cur->member_idx.push_back(i);
                continue;
            }
            // 瞬态（遮挡/转向过渡）：段很短且下一段能回到当前场景 -> 并入当前段
            bool transient = (s.end - s.start) <= opt.flicker_sec && i + 1 < segs.size() &&
                             std::max(sig_corr(segs[i + 1].sig, cur->first),
                                      sig_corr(segs[i + 1].sig, cur->ema)) >= opt.match_corr;
            if (transient) {
                cur->end = std::max(cur->end, s.end);
                cur->member_idx.push_back(i);
                continue;
            }
        }
        SceneGroup g;
        g.label = scene_letter(static_cast<int>(tl.groups.size()));
        g.start = s.start;
        g.end = s.end;
        g.first = s.sig;
        g.ema = s.sig;
        g.member_idx.push_back(i);
        tl.groups.push_back(std::move(g));
        cur = &tl.groups.back();
    }
    return tl;
}

std::string scenes_file(const std::string& out_dir) {
    return join_path(join_path(join_path(out_dir, "data"), "scenes"), "segments.jsonl");
}

void SceneStore::load_all() {
    std::lock_guard<std::mutex> lk(mtx_);
    segs_.clear();
    std::string text;
    if (!read_text(scenes_file(out_dir_), text)) return;
    std::istringstream in(text);
    std::string line;
    while (std::getline(in, line)) {
        SceneSegment s;
        if (parse_seg_line(line, s)) segs_.push_back(s);
    }
}

void SceneStore::reload() { load_all(); }

void SceneStore::remove_source(const std::string& source) {
    std::lock_guard<std::mutex> lk(mtx_);
    std::vector<SceneSegment> kept;
    for (const SceneSegment& s : segs_)
        if (s.source != source) kept.push_back(s);
    segs_ = kept;
    std::ostringstream o;
    for (const SceneSegment& s : segs_) o << seg_json(s) << "\n";
    write_text(scenes_file(out_dir_), o.str());
}

void SceneStore::append(const SceneSegment& seg) {
    std::lock_guard<std::mutex> lk(mtx_);
    segs_.push_back(seg);
    write_text(scenes_file(out_dir_), seg_json(seg) + "\n", true);
}

std::string seg_json(const SceneSegment& s) {
    std::ostringstream o;
    o << "{\"start\":" << json_quote(fmt_iso(s.start))
      << ",\"end\":" << json_quote(fmt_iso(s.end))
      << ",\"source\":" << json_quote(s.source) << ",\"sig\":[";
    for (int i = 0; i < 64; ++i) {
        if (i) o << ",";
        char b[16];
        std::snprintf(b, sizeof(b), "%.0f", s.sig[static_cast<size_t>(i)]);
        o << b;
    }
    o << "]}";
    return o.str();
}

bool parse_seg_line(const std::string& line, SceneSegment& out) {
    Json j = parse_json(line);
    if (j.kind != Json::Kind::Obj || j.obj.empty()) return false;
    const Json* st = j.get("start");
    const Json* en = j.get("end");
    const Json* src = j.get("source");
    const Json* sig = j.get("sig");
    if (!st || !en || !sig || sig->arr.size() != 64) return false;
    out.start = parse_iso_epoch(st->as_string());
    out.end = parse_iso_epoch(en->as_string());
    out.source = src ? src->as_string() : "";
    for (int i = 0; i < 64; ++i) out.sig[static_cast<size_t>(i)] = sig->arr[i].as_num(0);
    return out.end >= out.start;
}

SceneTimeline load_scene_timeline(const std::string& out_dir, const SceneOptions& opt) {
    SceneStore st(out_dir);
    return build_scenes(st.segments(), opt);
}

std::string scene_label_at(const std::vector<SceneGroup>& groups, double epoch) {
    for (const SceneGroup& g : groups)
        if (epoch >= g.start && epoch <= g.end) return g.label;
    return "";
}

void write_scene_report(const std::string& out_dir,
                        const std::vector<SceneGroup>& groups,
                        const std::vector<SceneSegment>& segs) {
    std::ostringstream h;
    h << "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
      << "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
      << "<title>场景时间线</title><style>"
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
      << "th,td{padding:9px 12px;text-align:left;border-bottom:1px solid #21262d;font-size:13px;vertical-align:middle}"
      << "th{color:#8b949e;font-weight:500;background:#1c2128}"
      << "tr:last-child td{border-bottom:none}.tag{color:#3fb950}"
      << ".badge{display:inline-block;min-width:26px;text-align:center;background:#1f6feb;"
         "color:#fff;border-radius:6px;padding:2px 8px;font-weight:600}"
      << ".mos{display:grid;grid-template-columns:repeat(8,7px);gap:1px}"
      << ".mos i{display:block;width:7px;height:7px}"
      << ".empty{color:#6e7681;padding:18px}"
      << "</style></head><body><div class=\"wrap\">"
      << "<h1>场景时间线</h1>"
      << "<div class=\"sub\">xiaomicamera-cpp · 摄像头摆放阶段聚类 · 只与当前场景比、不回头 · 数据不上传</div>";
    if (groups.empty()) {
        h << "<div class=\"empty\">还没有场景分段。跑一次 --source / --folder-once 后自动生成。</div>";
    } else {
        double span0 = groups.front().start, span1 = groups.front().end;
        for (const SceneGroup& g : groups) { span0 = std::min(span0, g.start); span1 = std::max(span1, g.end); }
        h << "<div class=\"cards\">"
          << "<div class=\"card\"><b>" << groups.size() << "</b><span>场景数</span></div>"
          << "<div class=\"card\"><b>" << segs.size() << "</b><span>原始分段</span></div>"
          << "<div class=\"card\"><b>" << fmt_day(span0) << "</b><span>最早</span></div>"
          << "<div class=\"card\"><b>" << fmt_day(span1) << "</b><span>最晚</span></div>"
          << "</div><h2>场景一览（时间顺序）</h2><table>"
          << "<tr><th>场景</th><th>开始</th><th>结束</th><th>跨度</th><th>分段</th>"
             "<th>来源文件数</th><th>指纹</th></tr>";
        for (const SceneGroup& g : groups) {
            std::string mosaic = "<div class=\"mos\">";
            double gmax = 1;
            for (int i = 0; i < 64; ++i) gmax = std::max(gmax, g.ema[static_cast<size_t>(i)]);
            for (int i = 0; i < 64; ++i) {
                int v = static_cast<int>(255.0 * g.ema[static_cast<size_t>(i)] / gmax + 0.5);
                char buf[64];
                std::snprintf(buf, sizeof(buf), "<i style=\"background:rgb(%d,%d,%d)\"></i>", v, v, v);
                mosaic += buf;
            }
            mosaic += "</div>";
            std::map<std::string, int> files;
            for (size_t idx : g.member_idx)
                if (!segs[idx].source.empty()) files[segs[idx].source]++;
            h << "<tr><td><span class=\"badge\">" << g.label << "</span></td>"
              << "<td>" << fmt_iso(g.start) << "</td><td>" << fmt_iso(g.end) << "</td>"
              << "<td>" << fmt_span(g.end - g.start) << "</td>"
              << "<td>" << g.member_idx.size() << "</td><td>" << files.size() << "</td>"
              << "<td>" << mosaic << "</td></tr>";
        }
        h << "</table><h2>切换点</h2><table><tr><th>时间</th><th>从</th><th>到</th></tr>";
        for (size_t i = 1; i < groups.size(); ++i)
            h << "<tr><td>" << fmt_iso(groups[i].start) << "</td><td><span class=\"badge\">"
              << groups[i - 1].label << "</span></td><td><span class=\"badge\">"
              << groups[i].label << "</span></td></tr>";
        h << "</table>";
    }
    h << "</div></body></html>";
    write_text(join_path(join_path(out_dir, "reports"), "scenes.html"), h.str());
}

}  // namespace xc
