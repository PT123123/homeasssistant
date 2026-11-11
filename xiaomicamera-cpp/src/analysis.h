// 分析核心的公共声明：供 CLI (main.cpp) 与控制台 (console.cpp) 共用。
// 不引入任何第三方依赖，纯 C++17 标准库 + 系统库。
#pragma once
#include <atomic>
#include <functional>
#include <string>
#include <vector>

#include "analyzer.h"
#include "ha_upload.h"
#include "store.h"
#include "util.h"

namespace xc {

// 全局运行选项（原 main.cpp 内联结构，提取到此处以便控制台复用）
struct AppOptions {
    Config cfg;
    std::string config_path = "config.toml";
    std::string out_dir = "out";
    std::string source;
    std::string folder_dir;
    std::string ffmpeg = "ffmpeg";
    std::string ffprobe = "ffprobe";
    bool folder_once = false;
    bool folder_watch = false;
    bool force = false;
    bool dry_run = false;
    bool selftest = false;
    double max_seconds = 0;
    double fps_override = 0;
    int width_override = 0;
    HaConfig ha;
    bool ha_dry_run = false;
    int week_days = 0;
    bool extract_clips = false;
    bool console = false;       // 启动 Web 控制台
    int console_port = 0;       // 控制台端口（0=自动从 7788 起）
    int jobs = 0;               // 存量目录并行 worker 数（0=自动：核数一半，上限 8）
    bool fast_scan = false;     // 关键帧快扫（-skip_frame nokey）：粗扫提速，事件边界 ±一个 GOP
    bool report_scenes = false; // 独立重建场景时间线并写 reports/scenes.html
    bool export_bundle = false; // 结束时导出 agent bundle（out/agent/latest.json）
    std::string task_path;      // --task <file>：xc-task/1.0 任务规格（见 AGENT_IO.md）
    std::string from_day;       // bundle 范围下限 YYYY-MM-DD（空 = 不限）
    std::string to_day;         // bundle 范围上限 YYYY-MM-DD

    // CLI 显式覆盖标记：档位不得覆盖用户手填的值
    bool fps_explicit = false;
    bool width_explicit = false;
    bool fast_scan_explicit = false;
    std::string preset = "balanced";  // fast | balanced | fine
};

// ---- 分析档位：性能 ↔ 信息量的三档权衡 ----
//   fast     极速：强制关键帧快扫、1fps、160px、场景窗口 20s —— 整盘粗扫最快
//   balanced 均衡：按 config.toml 当前值跑（默认档）
//   fine     精细：关快扫、2fps、320px、场景窗口 5s/阈值 0.78、质心加倍 —— 边界更细
// normalize：trim/小写，非法名回落 "balanced"。
std::string normalize_preset(const std::string& name);
// 按档位改写 a（尊重 CLI 显式覆盖；会改写 a.cfg 里 folder/scene/motion 的原始键，
// 使 make_*_options 自然生效）。name 为空表示不改。
void apply_preset(AppOptions& a, const std::string& name);

class SceneStore;  // scene.h（时序场景聚类，见 scene.h）

// 把用户请求的并行数收敛到安全范围（>=1，<=16）；0 或负数表示自动。
int clamp_jobs(int requested);

// 分析一路源（文件或 RTSP），返回产生的事件数。
//   on_event  : 每产出一个事件时回调（控制台用它计数/推送），可为空。
//   stop      : 非空时，循环分析（RTSP 重连 / 长文件）会检查此标志以便随时停止。
// touched_days 会被追加本分析触及的日期（YYYY-MM-DD）。
int analyze_stream(const AppOptions& a, EventStore& store, const std::string& input,
                   double start_epoch, bool realtime, double fps, int width,
                   std::vector<std::string>& touched_days,
                   std::function<void(const MotionEvent&)> on_event = {},
                   std::atomic<bool>* stop = nullptr,
                   double* video_sec_out = nullptr,  // 非空时回传处理过的录像秒数
                   SceneStore* scenes = nullptr);    // 非空且 [scene] enabled 时做场景分段

// 扫一遍存量目录并分析。返回处理的文件数。
//   width: 分析宽度（与 analyze_stream 一致）。
//   log  : 进度回调（控制台用它转发到任务日志）。
int analyze_folder(const AppOptions& a, EventStore& store, const std::string& dir,
                   bool force, int width, std::vector<std::string>& touched,
                   std::function<void(const std::string&)> log = {},
                   SceneStore* scenes = nullptr);

// 用 ffprobe 取媒体时长（秒）；失败返回 0。供任务模式做 mtime 倒推。
double probe_media_duration(const AppOptions& a, const std::string& file);

}  // namespace xc
