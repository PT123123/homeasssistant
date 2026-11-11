#include "analyzer.h"

#include <algorithm>
#include <cmath>

#include "util.h"

namespace xc {

static const char* ZONES[3][3] = {
    {"左上", "中上", "右上"},
    {"左中", "中中", "右中"},
    {"左下", "中下", "右下"},
};

std::string Analyzer::zone_name(int row, int col) {
    row = std::max(0, std::min(2, row));
    col = std::max(0, std::min(2, col));
    return ZONES[row][col];
}

std::string MotionEvent::zone() const {
    int best = -1;
    std::string name = "未知";
    for (const auto& kv : zones) {
        if (kv.second > best) { best = kv.second; name = kv.first; }
    }
    return name;
}

bool Analyzer::pixel_enabled(int x, int y, int w, int h) const {
    double nx = static_cast<double>(x) / std::max(1, w);
    double ny = static_cast<double>(y) / std::max(1, h);
    for (const auto& r : opt_.exclude_roi) {
        if (nx >= r[0] && ny >= r[1] && nx < r[2] && ny < r[3]) return false;
    }
    if (!opt_.include_roi.empty()) {
        for (const auto& r : opt_.include_roi) {
            if (nx >= r[0] && ny >= r[1] && nx < r[2] && ny < r[3]) return true;
        }
        return false;
    }
    return true;
}

void Analyzer::ensure_mask(int w, int h) {
    if (mask_w_ == w && mask_h_ == h && !mask_.empty()) return;
    mask_w_ = w;
    mask_h_ = h;
    mask_.assign(static_cast<size_t>(w) * h, 0);
    int valid = 0;
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x)
            if (pixel_enabled(x, y, w, h)) {
                mask_[static_cast<size_t>(y) * w + x] = 1;
                ++valid;
            }
    mask_valid_ = valid;
}

FrameResult Analyzer::compare(const Frame& f) {
    FrameResult res;
    const size_t n = f.gray.size();
    if (n < 4) return res;
    int w = f.width;
    int h = f.height;
    if (w <= 0 || h <= 0 || static_cast<size_t>(w) * h != n) return res;

    ensure_mask(w, h);
    if (mask_valid_ == 0) return res;
    const int valid = mask_valid_;

    double sum_cur = 0;
    const uint8_t* cur = f.gray.data();
    const uint8_t* m = mask_.data();
    const int total = w * h;
    for (int i = 0; i < total; ++i)
        if (m[i]) sum_cur += cur[i];
    double cur_mean = sum_cur / valid;

    if (prev_.size() != n) {
        prev_ = f.gray;
        prev_mean_ = cur_mean;
        res.suppressed = true;  // 首帧只建背景
        return res;
    }

    // 亮度突变（开灯 / 关灯 / 画面切换）整帧丢弃
    if (opt_.bright_jump > 0 && prev_mean_ >= 0 &&
        std::fabs(cur_mean - prev_mean_) > opt_.bright_jump) {
        prev_ = f.gray;
        prev_mean_ = cur_mean;
        res.suppressed = true;
        return res;
    }

    long changed = 0;
    double sx = 0, sy = 0;
    const uint8_t* prv = prev_.data();
    for (int i = 0; i < total; ++i) {
        if (!m[i]) continue;
        int d = static_cast<int>(cur[i]) - static_cast<int>(prv[i]);
        if (std::abs(d) >= opt_.diff_threshold) {
            ++changed;
            sx += i % w;
            sy += i / w;
        }
    }
    prev_ = f.gray;
    prev_mean_ = cur_mean;

    res.ratio = static_cast<double>(changed) / valid;
    // 全画面变化（云台转动 / 大切换）直接判为「非真实运动」
    if (opt_.global_motion_reject && res.ratio >= opt_.global_motion_ratio) {
        res.suppressed = true;
        return res;
    }
    res.moving = res.ratio >= opt_.min_area_ratio;
    if (changed > 0) {
        double cx = (sx / changed) / w;
        double cy = (sy / changed) / h;
        res.cx = cx;
        res.cy = cy;
        res.has_centroid = true;
        res.zone = zone_name(static_cast<int>(cy * 3.0), static_cast<int>(cx * 3.0));
    }
    return res;
}

void Analyzer::open_event(double t, double offset) {
    ev_ = MotionEvent{};
    ev_.start = t;
    ev_.end = t;
    ev_.source = source_;
    ev_.clip_offset_start = offset;
    in_event_ = true;
}

bool Analyzer::close_event(MotionEvent& out) {
    if (!in_event_) return false;
    in_event_ = false;
    motion_run_ = 0;
    idle_run_ = 0;
    if (ev_.samples <= 0) return false;
    out = ev_;
    return true;
}

bool Analyzer::push(const Frame& f, MotionEvent& closed) {
    double dt = 1.0 / std::max(0.01, opt_.fps);
    last_frame_epoch_ = f.epoch;
    FrameResult r = compare(f);

    if (r.suppressed) {
        // 抑制帧当作静止：只推进 idle，不打断已有事件的计时基线
        idle_run_ += dt;
        motion_run_ = 0;
        if (in_event_ && idle_run_ >= opt_.idle_timeout_sec) return close_event(closed);
        return false;
    }

    if (r.moving) {
        motion_run_ += dt;
        idle_run_ = 0;
        if (!in_event_) {
            if (motion_run_ + 1e-6 >= opt_.min_duration_sec) {
                // 事件起点回退到这一串连续运动的开始
                double t0 = f.epoch - motion_run_ + dt;
                double o0 = std::max(0.0, f.offset_sec - motion_run_ + dt);
                open_event(t0, o0);
            }
        }
        if (in_event_) {
            ++ev_.samples;
            ev_.motion_sum += r.ratio;
            ev_.peak = std::max(ev_.peak, r.ratio);
            ev_.end = f.epoch;
            if (!r.zone.empty()) ev_.zones[r.zone] += 1;
            if (r.has_centroid && ev_.samples % std::max(1, opt_.centroid_every) == 0 &&
                ev_.centroids.size() < 16)
                ev_.centroids.push_back({f.epoch - ev_.start, r.cx, r.cy});
        }
    } else {
        idle_run_ += dt;
        motion_run_ = 0;
        if (in_event_ && idle_run_ >= opt_.idle_timeout_sec) return close_event(closed);
    }
    return false;
}

bool Analyzer::finish(MotionEvent& closed) {
    if (in_event_) {
        MotionEvent e;
        bool ok = close_event(e);
        if (ok) { e.truncated = false; closed = e; return true; }
    }
    return false;
}

}  // namespace xc
