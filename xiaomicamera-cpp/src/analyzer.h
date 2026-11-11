// 纯 C++ 运动分析：帧差 + 亮度突变抑制 + 全画面变化抑制 + ROI + 3x3 区域 + 事件状态机
#pragma once
#include <array>
#include <cstdint>
#include <map>
#include <string>
#include <vector>

#include "framesource.h"

namespace xc {

struct MotionEvent {
    double start = 0;
    double end = 0;
    int samples = 0;
    double motion_sum = 0;
    double peak = 0;
    std::map<std::string, int> zones;
    std::vector<std::array<double, 3>> centroids;  // [相对秒, cx, cy]
    std::string source;                            // 源文件（实时为空）
    double clip_offset_start = 0;                  // 事件起点在录像内的秒数
    bool truncated = false;

    std::string zone() const;
    double duration() const { return end - start; }
};

struct AnalyzerOptions {
    double fps = 2.0;
    double min_area_ratio = 0.005;
    double min_duration_sec = 1.5;
    double idle_timeout_sec = 6.0;
    bool global_motion_reject = true;
    double global_motion_ratio = 0.55;
    int diff_threshold = 18;
    double bright_jump = 25.0;
    int centroid_every = 4;   // 每隔 N 个采样记录一次质心轨迹点（精细档 2）
    std::vector<std::array<double, 4>> include_roi;
    std::vector<std::array<double, 4>> exclude_roi;
};

struct FrameResult {
    double ratio = 0;         // 运动像素占比
    bool moving = false;
    bool suppressed = false;  // 被亮度突变 / 全画面变化抑制
    std::string zone;
    double cx = 0.5, cy = 0.5;
    bool has_centroid = false;
};

class Analyzer {
public:
    explicit Analyzer(AnalyzerOptions opt) : opt_(std::move(opt)) {}
    void set_source(const std::string& s) { source_ = s; }

    // 消费一帧；若刚好闭合一个事件，写入 closed 并返回 true
    bool push(const Frame& f, MotionEvent& closed);
    // 源结束时冲刷未闭合事件
    bool finish(MotionEvent& closed);
    // 每个存量录像独立重置背景，避免跨文件误判
    void reset_background() { prev_.clear(); }
    const AnalyzerOptions& options() const { return opt_; }

    // 暴露给自检用
    static std::string zone_name(int row, int col);

private:
    bool pixel_enabled(int x, int y, int w, int h) const;
    FrameResult compare(const Frame& f);
    void open_event(double t, double offset);
    bool close_event(MotionEvent& out);

    AnalyzerOptions opt_;
    std::string source_;
    std::vector<uint8_t> prev_;
    double prev_mean_ = -1;
    double motion_run_ = 0;
    double idle_run_ = 0;
    bool in_event_ = false;
    MotionEvent ev_;
    double last_frame_epoch_ = 0;

    // ROI 掩码缓存：按帧尺寸构建一次，逐帧只查表（免去每像素除法 + rect 遍历）
    std::vector<uint8_t> mask_;   // 1 = 参与分析
    int mask_w_ = 0, mask_h_ = 0;
    int mask_valid_ = 0;          // 掩码内像素数
    void ensure_mask(int w, int h);
};

}  // namespace xc
