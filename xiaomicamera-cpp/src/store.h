// 事件落盘（JSONL，字段与 Python 版兼容）、深色 HTML 日报、回看索引、processed 去重
#pragma once
#include <map>
#include <mutex>
#include <string>
#include <vector>

#include "analyzer.h"
#include "util.h"

namespace xc {

struct StoreOptions {
    std::string out_dir = "out";       // data/ 与 reports/ 都挂在它下面
    double merge_gap_sec = 90;
};

class EventStore {
public:
    explicit EventStore(StoreOptions opt);

    static std::string event_json(const MotionEvent& ev);
    static Json json_to_event(const std::string& line);

    void append(const MotionEvent& ev);
    // 重跑同一源文件时撤掉它上次产生的事件，返回受影响的日期
    std::vector<std::string> remove_source(const std::string& source);
    std::vector<Json> load_day(const std::string& day) const;
    void write_report(const std::string& day);
    void write_index(const std::string& day);
    // 聚合最近 n 天的事件成一份周报
    void write_week_report(int days);
    std::vector<std::string> all_days() const;

    bool already(const std::string& key, int64_t size, int64_t signature) const;
    void mark(const std::string& key, int64_t size, int64_t signature,
              const std::string& source, int events);
    void flush_state();

    std::string events_dir() const;
    std::string reports_dir() const;

private:
    void load_state();
    std::string event_path(const std::string& day) const;

    StoreOptions opt_;
    mutable std::recursive_mutex mtx_;  // 控制台多线程下保护落盘与状态
    std::map<std::string, Json> state_;
};

}  // namespace xc
