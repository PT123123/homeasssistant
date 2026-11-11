// xiaomicamera-cpp: 基础工具（零第三方依赖）
#pragma once
#include <array>
#include <cstdint>
#include <map>
#include <string>
#include <vector>

namespace xc {

// ---------- 字符串 / 路径 ----------
std::string trim(const std::string& s);
std::string lower(std::string s);
bool ends_with(const std::string& s, const std::string& suffix);
bool starts_with(const std::string& s, const std::string& prefix);
std::string join_path(const std::string& a, const std::string& b);
std::string dir_name(const std::string& p);
std::string base_name(const std::string& p);
std::string file_ext(const std::string& p);
std::string normalize_path(std::string p);
bool is_file(const std::string& p);
bool is_dir(const std::string& p);
int64_t file_size(const std::string& p);
int64_t file_signature(const std::string& p);  // 去重签名：修改时间毫秒
double file_mtime_epoch(const std::string& p); // Unix epoch 秒，用于时间倒推
void make_dirs(const std::string& p);
bool read_text(const std::string& p, std::string& out);
bool write_text(const std::string& p, const std::string& content, bool append = false);
std::vector<std::string> list_files(const std::string& dir,
                                    const std::vector<std::string>& exts,
                                    bool recursive, int max_depth, size_t max_count);
std::string to_lower_path_key(const std::string& p);

// ---------- 时间（本地时区） ----------
struct TimeParts {
    int year = 1970, mon = 1, day = 1, hour = 0, min = 0, sec = 0;
};
double now_epoch();
TimeParts local_parts(double epoch);
double make_epoch(const TimeParts& t);            // 本地时间 -> epoch
std::string fmt_day(double epoch);                // 2026-11-10
std::string fmt_hms(double epoch);                // 18:16:38
std::string fmt_iso(double epoch);                // 2026-11-10T18:16:38
std::string fmt_hhmm(double epoch);               // 18:16
std::string fmt_clock(double seconds);            // 1h 02m / 3m 20s
// fmt_iso 的逆运算（本地时区）；解析失败返回 0
double parse_iso_epoch(const std::string& iso);

// 从文件名/目录名解析录像起始时间；解析不到返回 false
bool parse_path_time(const std::string& path, double fallback_epoch, double& out_epoch);

// ---------- 极简 JSON ----------
struct Json {
    enum class Kind { Null, Bool, Num, Str, Arr, Obj } kind = Kind::Null;
    bool b = false;
    double num = 0;
    std::string str;
    std::vector<Json> arr;
    std::map<std::string, Json> obj;

    const Json* get(const std::string& key) const;
    std::string as_string() const;
    double as_num(double fallback = 0) const;
};
Json parse_json(const std::string& text);
std::string json_escape(const std::string& s);
std::string json_quote(const std::string& s);
// 把解析出的 Json 重新序列化为字符串（indent>0 时逐层缩进，便于调试）
std::string json_stringify(const Json& j, int indent = 0);

// ---------- 极简 TOML ----------
// 只支持本项目 config.toml 用到的语法：[section]、key = 标量/数组、# 注释
struct Config {
    std::map<std::string, std::map<std::string, std::string>> raw;

    bool load(const std::string& path);
    std::string str(const std::string& sec, const std::string& key,
                    const std::string& fallback = "") const;
    double num(const std::string& sec, const std::string& key, double fallback = 0) const;
    int integer(const std::string& sec, const std::string& key, int fallback = 0) const;
    bool boolean(const std::string& sec, const std::string& key, bool fallback = false) const;
    std::vector<std::string> str_array(const std::string& sec, const std::string& key) const;
    // "[[0.0, 0.45, 1.0, 1.0], ...]" -> 归一化矩形
    std::vector<std::array<double, 4>> rects(const std::string& sec,
                                              const std::string& key) const;
};

}  // namespace xc
