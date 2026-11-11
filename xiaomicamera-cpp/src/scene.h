// 时序场景聚类：识别「摄像头摆放位置」的阶段变化。
// 摄像头大部分时间静止，位置几年一换、中途可能调整视角；一旦从场景 A 换到 B，
// 一般不会再回到 A。因此聚类是时序相关的：按时间顺序链式分段，只与当前场景比，
// 永不回头合并；短于 flicker_sec 的扰动段（遮挡/转向过渡）向前合并。
// 指纹 = 10 秒窗口的 8x8 块均值灰度，比较用零均值归一化相关（皮尔逊），抗昼夜/曝光差异。
#pragma once
#include <array>
#include <mutex>
#include <string>
#include <vector>

#include "framesource.h"
#include "util.h"

namespace xc {

using Sig = std::array<double, 64>;  // 8x8 块均值（0~255，未归一化）

struct SceneOptions {
    bool enabled = true;
    double window_sec = 10.0;   // 每个指纹窗口覆盖的源时长
    double match_corr = 0.82;   // 与当前场景相关性 >= 此值 = 同一场景
    double flicker_sec = 30.0;  // 短于此的分段视为过渡/遮挡，向前合并
    double flush_sec = 1800.0;  // 实时模式分段最长落地间隔（重建时会合并回同场景）
    double ema_alpha = 0.25;    // 场景代表指纹的缓动系数（吸收季节/光照缓变）
};

SceneOptions make_scene_options(const Config& cfg);

// 8x8 块均值指纹
Sig sig_from_frame(const Frame& f);
// 皮尔逊相关（各自零均值）；任一方近乎纯平（无结构）时返回 0
double sig_corr(const Sig& a, const Sig& b);

struct SceneSegment {
    double start = 0, end = 0;  // epoch 秒
    std::string source;         // 源文件路径（实时为空）
    Sig sig{};                  // 该段代表指纹
};

// 流式观测器：逐帧喂入，场景切换确认后产出闭合分段。
// 换场景需连续 miss_ 窗（抗噪）；新段起点回溯到第一个不匹配窗口的开头（不留空档）。
class SceneWatcher {
public:
    SceneWatcher() = default;
    SceneWatcher(SceneOptions o, std::string source)
        : opt_(o), source_(std::move(source)) {}

    // 消费一帧；若刚好确认场景切换（或实时长段落地），写入 closed 并返回 true
    bool push(const Frame& f, SceneSegment& closed);
    // 源结束时收尾，返回最后一段
    bool finish(SceneSegment& closed);

private:
    bool on_window(const Sig& w, double win_start, double epoch, SceneSegment& closed);

    SceneOptions opt_;
    std::string source_;
    Sig acc_{};              // 窗口内块均值累加
    int n_ = 0;              // 窗口内帧数
    double win_start_ = 0;   // 当前窗口起始 epoch
    bool has_cur_ = false;
    Sig first_{}, ema_{};    // 当前场景的初始/缓动代表指纹
    int miss_ = 0;           // 连续不匹配窗口数
    double first_miss_ = 0;  // 第一个不匹配窗口的起点（新场景的回溯起点）
    double last_good_ = 0;   // 最后一个匹配窗口的终点（当前段的结束）
    double last_epoch_ = 0;  // 最后一次见到的帧时间
    SceneSegment cur_;
};

std::string scene_letter(int idx);  // 0->A ... 25->Z, 26->AA ...

struct SceneGroup {
    std::string label;                 // 场景 A/B/C...（按时间顺序）
    double start = 0, end = 0;
    Sig first{}, ema{};
    // 成员在原分段数组里的下标（不存指针：build_scenes 内部的局部数组会析构，
    // 存裸指针就是 use-after-free——曾导致 --report-scenes 偶发 abort）
    std::vector<size_t> member_idx;
};

// 分段 + 重建结果的配套返回（groups[i].member_idx 指向 segs）
struct SceneTimeline {
    std::vector<SceneSegment> segs;
    std::vector<SceneGroup> groups;
};

// 时序链式重建：分段按 start 排序（返回的 segs 是排序后的副本，member_idx 指向它），
// 只与当前场景比（不回头）；短于 flicker_sec 的段若下一段能回到当前场景，则视为过渡并入。
// 结果与文件处理顺序无关（纯函数），重跑稳定。
SceneTimeline build_scenes(const std::vector<SceneSegment>& segs, const SceneOptions& opt);

// ---- 落盘（data/scenes/segments.jsonl，追加式）----
class SceneStore {
public:
    explicit SceneStore(std::string out_dir) : out_dir_(std::move(out_dir)) { load_all(); }

    // 重跑同一源前先撤旧分段
    void remove_source(const std::string& source);
    void append(const SceneSegment& seg);
    const std::vector<SceneSegment>& segments() const { return segs_; }
    void reload();

private:
    void load_all();
    std::string out_dir_;
    std::vector<SceneSegment> segs_;
    std::mutex mtx_;
};

std::string seg_json(const SceneSegment& s);
bool parse_seg_line(const std::string& line, SceneSegment& out);

// 读盘 + 重建场景时间线（供报表/控制台/事件标注共用）
SceneTimeline load_scene_timeline(const std::string& out_dir, const SceneOptions& opt);
// epoch 落在哪个场景组；无覆盖返回 ""
std::string scene_label_at(const std::vector<SceneGroup>& groups, double epoch);

// 场景时间线报告 reports/scenes.html（深色，含每场景 8x8 指纹马赛克）
void write_scene_report(const std::string& out_dir,
                        const std::vector<SceneGroup>& groups,
                        const std::vector<SceneSegment>& segs);

}  // namespace xc
