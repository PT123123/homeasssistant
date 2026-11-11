// Agent I/O 契约：给下游 agent 机器可读的输出（bundle）与统一任务输入（task）。
// 人类仍看 HTML 报表；agent 只需要 latest.json / result.json / HTTP 路由。
// 契约文档见 AGENT_IO.md；schema 带版本号，改动必须升版本。
#pragma once
#include <string>

#include "analysis.h"
#include "util.h"

namespace xc {

// ---- 输出：agent bundle（自包含 JSON，一个文件含全部结论）----
struct BundleOptions {
    std::string from_day;   // YYYY-MM-DD，空 = 不限
    std::string to_day;     // YYYY-MM-DD，空 = 不限
    size_t max_events = 5000;
    std::string preset;
};

// 构建并写 bundle 到 <out>/agent/bundle_<时间戳>.json，并覆写 <out>/agent/latest.json。
// 返回 latest.json 的路径（agent 永远只读它）。
std::string export_agent_bundle(const AppOptions& a, EventStore& store,
                                const BundleOptions& opt);

// ---- 输入：任务规格（xc-task/1.0）----
// 校验任务 JSON；0 = 通过，否则返回非 0 且 err 填中文原因。
int validate_task(const Json& t, std::string& err);

// 执行任务并把结果写到 result_path（返回值即结果 JSON 字符串）。
// base 提供已加载的 config 与默认 out_dir；本函数按 task 覆盖 out_dir/preset/jobs。
// 支持 op：export | analyze_folder | analyze_source | scene_report | week_report。
std::string run_task(const AppOptions& base, const Json& task,
                     const std::string& result_path);

}  // namespace xc
