#include "util.h"

#include <algorithm>
#include <array>
#include <cctype>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <ctime>
#include <filesystem>
#include <thread>
#include <fstream>
#include <iomanip>
#include <regex>
#include <sstream>

namespace fs = std::filesystem;
namespace xc {

// ---------------- 字符串 / 路径 ----------------
std::string trim(const std::string& s) {
    size_t a = 0, b = s.size();
    while (a < b && std::isspace(static_cast<unsigned char>(s[a]))) ++a;
    while (b > a && std::isspace(static_cast<unsigned char>(s[b - 1]))) --b;
    return s.substr(a, b - a);
}
std::string lower(std::string s) {
    for (char& c : s) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    return s;
}
bool ends_with(const std::string& s, const std::string& suffix) {
    return s.size() >= suffix.size() &&
           s.compare(s.size() - suffix.size(), suffix.size(), suffix) == 0;
}
bool starts_with(const std::string& s, const std::string& prefix) {
    return s.size() >= prefix.size() && s.compare(0, prefix.size(), prefix) == 0;
}
std::string normalize_path(std::string p) {
    std::replace(p.begin(), p.end(), '\\', '/');
    return p;
}
std::string join_path(const std::string& a, const std::string& b) {
    if (a.empty()) return b;
    std::string r = normalize_path(a);
    while (!r.empty() && r.back() == '/') r.pop_back();
    return r + "/" + normalize_path(b);
}
std::string dir_name(const std::string& p) {
    std::string n = normalize_path(p);
    size_t i = n.find_last_of('/');
    return i == std::string::npos ? "." : n.substr(0, i);
}
std::string base_name(const std::string& p) {
    std::string n = normalize_path(p);
    size_t i = n.find_last_of('/');
    return i == std::string::npos ? n : n.substr(i + 1);
}
std::string file_ext(const std::string& p) {
    std::string b = base_name(p);
    size_t i = b.find_last_of('.');
    return i == std::string::npos ? "" : lower(b.substr(i));
}
std::string to_lower_path_key(const std::string& p) { return lower(normalize_path(p)); }

bool is_file(const std::string& p) {
    std::error_code ec;
    return fs::is_regular_file(fs::u8path(p), ec);
}
bool is_dir(const std::string& p) {
    std::error_code ec;
    return fs::is_directory(fs::u8path(p), ec);
}
int64_t file_size(const std::string& p) {
    std::error_code ec;
    auto n = fs::file_size(fs::u8path(p), ec);
    if (!ec) return static_cast<int64_t>(n);
    // 短暂锁住（杀软扫盘 / NAS SMB 瞬断）会让 file_size 报错；重试最多 3 次，
    // 否则批量扫描时整批文件会被静默跳过（曾表现为 candidates 间歇为 0）。
    for (int i = 0; i < 3; ++i) {
        std::this_thread::sleep_for(std::chrono::milliseconds(120));
        n = fs::file_size(fs::u8path(p), ec);
        if (!ec) return static_cast<int64_t>(n);
    }
    return -1;
}
int64_t file_signature(const std::string& p) {
    // 必须用「Unix epoch 毫秒」：约 1.7e12，写进 JSON 的 double 后可精确往返。
    // 不能用 file_clock 的 tick —— Windows 以 1601 为纪元，数值超过 2^53，
    // 经 double 一转就丢精度，去重签名每次比较都不相等。
    return static_cast<int64_t>(std::llround(file_mtime_epoch(p) * 1000.0));
}
double file_mtime_epoch(const std::string& p) {
    std::error_code ec;
    auto ftime = fs::last_write_time(fs::u8path(p), ec);
    if (ec) return now_epoch();
    // C++17 的 file_clock 与 system_clock 不保证同一 epoch，用差值换算
    auto sctp = std::chrono::time_point_cast<std::chrono::system_clock::duration>(
        ftime - fs::file_time_type::clock::now() + std::chrono::system_clock::now());
    return std::chrono::duration<double>(sctp.time_since_epoch()).count();
}
void make_dirs(const std::string& p) {
    std::error_code ec;
    fs::create_directories(fs::u8path(p), ec);
}
bool read_text(const std::string& p, std::string& out) {
    std::ifstream f(fs::u8path(p), std::ios::binary);
    if (!f) return false;
    std::ostringstream ss;
    ss << f.rdbuf();
    out = ss.str();
    return true;
}
bool write_text(const std::string& p, const std::string& content, bool append) {
    make_dirs(dir_name(p));
    std::ofstream f(fs::u8path(p), std::ios::binary | (append ? std::ios::app : std::ios::trunc));
    if (!f) return false;
    f.write(content.data(), static_cast<std::streamsize>(content.size()));
    return static_cast<bool>(f);
}

std::vector<std::string> list_files(const std::string& dir,
                                    const std::vector<std::string>& exts,
                                    bool recursive, int max_depth, size_t max_count) {
    std::vector<std::string> out;
    std::error_code ec;
    if (!recursive) {
        for (fs::directory_iterator it(fs::u8path(dir), ec), end; !ec && it != end; it.increment(ec)) {
            if (!it->is_regular_file()) continue;
            std::string p = normalize_path(it->path().u8string());
            if (std::find(exts.begin(), exts.end(), file_ext(p)) != exts.end()) out.push_back(p);
            if (out.size() >= max_count) break;
        }
        return out;
    }
    for (fs::recursive_directory_iterator it(fs::u8path(dir), ec), end; !ec && it != end;
         it.increment(ec)) {
        if (it.depth() >= max_depth) {
            it.disable_recursion_pending();
            continue;
        }
        if (!it->is_regular_file()) continue;
        std::string p = normalize_path(it->path().u8string());
        if (std::find(exts.begin(), exts.end(), file_ext(p)) != exts.end()) out.push_back(p);
        if (out.size() >= max_count) break;
    }
    std::sort(out.begin(), out.end());
    return out;
}

// ---------------- 时间 ----------------
double now_epoch() {
    return std::chrono::duration<double>(
               std::chrono::system_clock::now().time_since_epoch()).count();
}
TimeParts local_parts(double epoch) {
    std::time_t t = static_cast<std::time_t>(epoch);
    std::tm lt{};
#ifdef _WIN32
    localtime_s(&lt, &t);
#else
    localtime_r(&t, &lt);
#endif
    TimeParts p;
    p.year = lt.tm_year + 1900;
    p.mon = lt.tm_mon + 1;
    p.day = lt.tm_mday;
    p.hour = lt.tm_hour;
    p.min = lt.tm_min;
    p.sec = lt.tm_sec;
    return p;
}
double make_epoch(const TimeParts& p) {
    std::tm lt{};
    lt.tm_year = p.year - 1900;
    lt.tm_mon = p.mon - 1;
    lt.tm_mday = p.day;
    lt.tm_hour = p.hour;
    lt.tm_min = p.min;
    lt.tm_sec = p.sec;
    lt.tm_isdst = -1;
    return static_cast<double>(std::mktime(&lt));
}
static std::string two(int v) {
    char b[8];
    std::snprintf(b, sizeof(b), "%02d", v);
    return b;
}
std::string fmt_day(double epoch) {
    TimeParts p = local_parts(epoch);
    return std::to_string(p.year) + "-" + two(p.mon) + "-" + two(p.day);
}
std::string fmt_hms(double epoch) {
    TimeParts p = local_parts(epoch);
    return two(p.hour) + ":" + two(p.min) + ":" + two(p.sec);
}
std::string fmt_hhmm(double epoch) {
    TimeParts p = local_parts(epoch);
    return two(p.hour) + ":" + two(p.min);
}
std::string fmt_iso(double epoch) { return fmt_day(epoch) + "T" + fmt_hms(epoch); }
std::string fmt_clock(double sec) {
    int s = static_cast<int>(sec + 0.5);
    if (s >= 3600) return std::to_string(s / 3600) + "h " + two((s % 3600) / 60) + "m";
    if (s >= 60) return std::to_string(s / 60) + "m " + two(s % 60) + "s";
    return std::to_string(s) + "s";
}

double parse_iso_epoch(const std::string& iso) {
    // "2026-11-10T18:16:38"（容许空格分隔、缺秒）
    int y = 0, mo = 0, d = 0, h = 0, mi = 0, sec = 0;
    if (std::sscanf(iso.c_str(), "%d-%d-%dT%d:%d:%d", &y, &mo, &d, &h, &mi, &sec) >= 5 ||
        std::sscanf(iso.c_str(), "%d-%d-%d %d:%d:%d", &y, &mo, &d, &h, &mi, &sec) >= 5) {
        if (y >= 1970 && mo >= 1 && mo <= 12 && d >= 1 && d <= 31)
            return make_epoch(TimeParts{y, mo, d, h, mi, sec});
    }
    return 0;
}

bool parse_path_time(const std::string& path, double fallback_epoch, double& out_epoch) {
    static const std::regex TS(
        R"((20\d{2})[-_.]?(\d{2})[-_.]?(\d{2})[-_.T ]?(\d{2})[:._-]?(\d{2})[:._-]?(\d{2}))");
    static const std::regex DATE(R"((20\d{2})[-_.]?(\d{2})[-_.]?(\d{2}))");
    TimeParts fb = local_parts(fallback_epoch > 0 ? fallback_epoch : now_epoch());

    auto to_int = [](const std::string& s) { return std::stoi(s); };
    for (auto it = std::sregex_iterator(path.begin(), path.end(), TS); it != std::sregex_iterator(); ++it) {
        std::smatch m = *it;
        try {
            TimeParts p{to_int(m[1]), to_int(m[2]), to_int(m[3]),
                        to_int(m[4]), to_int(m[5]), to_int(m[6])};
            if (p.mon >= 1 && p.mon <= 12 && p.day >= 1 && p.day <= 31 && p.hour <= 23 &&
                p.min <= 59 && p.sec <= 59) {
                out_epoch = make_epoch(p);
                return true;
            }
        } catch (...) { /* 继续找下一个匹配 */ }
    }
    // 只有日期：优先取紧随其后的「小时目录」，否则用 fallback 的时分秒
    std::smatch last;
    for (auto it = std::sregex_iterator(path.begin(), path.end(), DATE);
         it != std::sregex_iterator(); ++it) last = *it;
    if (!last.empty()) {
        try {
            TimeParts p{to_int(last[1]), to_int(last[2]), to_int(last[3]),
                        fb.hour, fb.min, fb.sec};
            if (p.mon >= 1 && p.mon <= 12 && p.day >= 1 && p.day <= 31) {
                std::string tail = path.substr(static_cast<size_t>(last.position() + last.length()));
                std::smatch hm;
                if (std::regex_search(tail, hm, std::regex(R"(^[^0-9]{0,3}(\d{1,2})(?:[^0-9]|$))"))) {
                    int h = to_int(hm[1]);
                    if (h >= 0 && h <= 23) { p.hour = h; p.min = 0; p.sec = 0; }
                }
                out_epoch = make_epoch(p);
                return true;
            }
        } catch (...) { /* fallthrough */ }
    }
    return false;
}

// ---------------- 极简 JSON ----------------
std::string json_escape(const std::string& s) {
    std::string out;
    out.reserve(s.size() + 8);
    for (unsigned char c : s) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char b[8];
                    std::snprintf(b, sizeof(b), "\\u%04x", c);
                    out += b;
                } else out += static_cast<char>(c);
        }
    }
    return out;
}
std::string json_quote(const std::string& s) { return "\"" + json_escape(s) + "\""; }

static void skip_ws(const std::string& s, size_t& i) {
    while (i < s.size() && std::isspace(static_cast<unsigned char>(s[i]))) ++i;
}
static Json parse_value(const std::string& s, size_t& i) {
    skip_ws(s, i);
    Json v;
    if (i >= s.size()) return v;
    char c = s[i];
    if (c == '"') {
        v.kind = Json::Kind::Str;
        ++i;
        while (i < s.size() && s[i] != '"') {
            if (s[i] == '\\' && i + 1 < s.size()) {
                ++i;
                char e = s[i];
                switch (e) {
                    case 'n': v.str += '\n'; break;
                    case 'r': v.str += '\r'; break;
                    case 't': v.str += '\t'; break;
                    case 'u': {
                        // 本项目事件里的中文为原样 UTF-8，\u 仅作兜底
                        if (i + 4 < s.size()) {
                            int code = 0;
                            std::sscanf(s.substr(i + 1, 4).c_str(), "%x", &code);
                            if (code >= 0x20 && code < 0x80) v.str += static_cast<char>(code);
                            i += 4;
                        }
                        break;
                    }
                    default: v.str += e; break;
                }
                ++i;
            } else v.str += s[i++];
        }
        if (i < s.size()) ++i;
        return v;
    }
    if (c == '{') {
        v.kind = Json::Kind::Obj;
        ++i;
        while (i < s.size()) {
            skip_ws(s, i);
            if (i < s.size() && s[i] == '}') { ++i; break; }
            if (i >= s.size() || s[i] != '"') break;
            Json key = parse_value(s, i);
            skip_ws(s, i);
            if (i < s.size() && s[i] == ':') ++i;
            v.obj[key.str] = parse_value(s, i);
            skip_ws(s, i);
            if (i < s.size() && s[i] == ',') { ++i; continue; }
            if (i < s.size() && s[i] == '}') { ++i; break; }
            break;
        }
        return v;
    }
    if (c == '[') {
        v.kind = Json::Kind::Arr;
        ++i;
        while (i < s.size()) {
            skip_ws(s, i);
            if (i < s.size() && s[i] == ']') { ++i; break; }
            v.arr.push_back(parse_value(s, i));
            skip_ws(s, i);
            if (i < s.size() && s[i] == ',') { ++i; continue; }
            if (i < s.size() && s[i] == ']') { ++i; break; }
            break;
        }
        return v;
    }
    if (s.compare(i, 4, "true") == 0) { v.kind = Json::Kind::Bool; v.b = true; i += 4; return v; }
    if (s.compare(i, 5, "false") == 0) { v.kind = Json::Kind::Bool; i += 5; return v; }
    if (s.compare(i, 4, "null") == 0) { i += 4; return v; }
    size_t j = i;
    while (j < s.size() && (std::isdigit(static_cast<unsigned char>(s[j])) || s[j] == '-' ||
                            s[j] == '+' || s[j] == '.' || s[j] == 'e' || s[j] == 'E')) ++j;
    if (j > i) {
        v.kind = Json::Kind::Num;
        try { v.num = std::stod(s.substr(i, j - i)); } catch (...) { v.num = 0; }
        v.str = s.substr(i, j - i);
        i = j;
    } else ++i;
    return v;
}
Json parse_json(const std::string& text) {
    size_t i = 0;
    return parse_value(text, i);
}
const Json* Json::get(const std::string& key) const {
    auto it = obj.find(key);
    return it == obj.end() ? nullptr : &it->second;
}
std::string Json::as_string() const { return kind == Kind::Str ? str : (kind == Kind::Num ? str : ""); }
double Json::as_num(double fallback) const { return kind == Kind::Num ? num : fallback; }

std::string json_stringify(const Json& j, int indent) {
    std::string pad(indent < 0 ? 0 : indent, ' ');
    std::string pad1 = (indent < 0) ? "" : (pad + "  ");
    auto esc_str = [](const std::string& s) -> std::string {
        std::string o = "\"";
        for (char c : s) {
            switch (c) {
                case '"': o += "\\\""; break;
                case '\\': o += "\\\\"; break;
                case '\n': o += "\\n"; break;
                case '\r': o += "\\r"; break;
                case '\t': o += "\\t"; break;
                default: o.push_back(c); break;
            }
        }
        o += "\"";
        return o;
    };
    switch (j.kind) {
        case Json::Kind::Null: return "null";
        case Json::Kind::Bool: return j.b ? "true" : "false";
        case Json::Kind::Num:
            // 解析出来的数字保留原始字面量（str）；程序构造的数字只有 num，
            // 必须从 num 格式化——否则一律输出 0（曾让控制台 API / 任务结果的
            // 所有构造数值字段静默变 0）。
            if (!j.str.empty()) return j.str;
            {
                double v = j.num;
                char b[40];
                if (std::fabs(v - std::round(v)) < 1e-9 && std::fabs(v) < 1e15)
                    std::snprintf(b, sizeof(b), "%.0f", v);
                else
                    std::snprintf(b, sizeof(b), "%.12g", v);
                return b;
            }
        case Json::Kind::Str: return esc_str(j.str);
        case Json::Kind::Arr: {
            std::string s = "[";
            for (size_t i = 0; i < j.arr.size(); ++i) {
                if (i) s += ",";
                if (indent >= 0) { s += "\n" + pad1; }
                s += json_stringify(j.arr[i], indent < 0 ? -1 : indent + 2);
            }
            if (indent >= 0 && !j.arr.empty()) s += "\n" + pad;
            s += "]";
            return s;
        }
        case Json::Kind::Obj: {
            std::string s = "{";
            bool first = true;
            for (const auto& kv : j.obj) {
                if (!first) s += ",";
                first = false;
                if (indent >= 0) { s += "\n" + pad1; }
                s += esc_str(kv.first) + ":" + json_stringify(kv.second, indent < 0 ? -1 : indent + 2);
            }
            if (indent >= 0 && !j.obj.empty()) s += "\n" + pad;
            s += "}";
            return s;
        }
    }
    return "null";
}

// ---------------- 极简 TOML ----------------
static std::string strip_comment(const std::string& line) {
    bool in_quote = false;
    for (size_t i = 0; i < line.size(); ++i) {
        if (line[i] == '"' && (i == 0 || line[i - 1] != '\\')) in_quote = !in_quote;
        if (line[i] == '#' && !in_quote) return line.substr(0, i);
    }
    return line;
}
bool Config::load(const std::string& path) {
    std::string text;
    if (!read_text(path, text)) return false;
    std::string section;
    std::istringstream in(text);
    std::string line;
    while (std::getline(in, line)) {
        std::string s = trim(strip_comment(line));
        if (s.empty()) continue;
        if (s.front() == '[' && s.back() == ']') {
            section = trim(s.substr(1, s.size() - 2));
            continue;
        }
        size_t eq = s.find('=');
        if (eq == std::string::npos) continue;
        std::string key = trim(s.substr(0, eq));
        std::string val = trim(s.substr(eq + 1));
        if (!val.empty() && val.front() == '"' && val.back() == '"' && val.size() >= 2)
            val = val.substr(1, val.size() - 2);
        raw[section][key] = val;
    }
    return true;
}
std::string Config::str(const std::string& sec, const std::string& key,
                        const std::string& fallback) const {
    auto a = raw.find(sec);
    if (a == raw.end()) return fallback;
    auto b = a->second.find(key);
    return b == a->second.end() ? fallback : b->second;
}
double Config::num(const std::string& sec, const std::string& key, double fallback) const {
    std::string v = str(sec, key, "");
    if (v.empty()) return fallback;
    try { return std::stod(v); } catch (...) { return fallback; }
}
int Config::integer(const std::string& sec, const std::string& key, int fallback) const {
    return static_cast<int>(num(sec, key, fallback));
}
bool Config::boolean(const std::string& sec, const std::string& key, bool fallback) const {
    std::string v = lower(str(sec, key, ""));
    if (v == "true") return true;
    if (v == "false") return false;
    return fallback;
}
std::vector<std::string> Config::str_array(const std::string& sec, const std::string& key) const {
    std::vector<std::string> out;
    std::string v = str(sec, key, "");
    static const std::regex quoted(R"re("([^"]*)")re");
    for (auto it = std::sregex_iterator(v.begin(), v.end(), quoted); it != std::sregex_iterator(); ++it)
        out.push_back((*it)[1]);
    return out;
}
std::vector<std::array<double, 4>> Config::rects(const std::string& sec,
                                                  const std::string& key) const {
    std::vector<std::array<double, 4>> out;
    std::string v = str(sec, key, "");
    static const std::regex number(R"(-?\d+(?:\.\d+)?)");
    std::vector<double> nums;
    for (auto it = std::sregex_iterator(v.begin(), v.end(), number); it != std::sregex_iterator(); ++it) {
        try { nums.push_back(std::stod((*it)[0])); } catch (...) { /* ignore */ }
    }
    for (size_t i = 0; i + 3 < nums.size(); i += 4)
        out.push_back({nums[i], nums[i + 1], nums[i + 2], nums[i + 3]});
    return out;
}

}  // namespace xc
