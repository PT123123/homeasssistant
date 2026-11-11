// 控制台共享状态 + 路由注册。把摄像头分析、HA 设备控制、回看等能力通过 HTTP 暴露给仪表盘。
#pragma once
#include <atomic>
#include <map>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "analysis.h"
#include "scene.h"
#include "webserver.h"

namespace xc {

struct Job {
    std::string id;
    std::string kind;      // source | folder | realtime
    std::string input;
    std::string status;    // queued | running | done | error
    double started = 0, finished = 0;
    int events = 0;
    std::string message;
    std::vector<std::string> log;
};

struct HaControl {
    std::string base;     // http://host:8123（无末尾斜杠）
    std::string token;    // 长期访问令牌
    std::string device = "livingroom";
    bool enabled = false;
    bool dry_run = false;
    bool connected = false;
    std::string error;
    double ts = 0;
    std::vector<Json> states;  // 原始 HA /api/states
};

struct ConsoleContext {
    AppOptions a;
    EventStore* store = nullptr;
    SceneStore* scene_store = nullptr;   // 时序场景分段（scene.h），可空
    HaControl ha;
    bool auto_discover = true;   // base 为空时启动自动扫局域网找 HA
    bool discovered = false;     // 本次运行是否通过发现拿到了 base
    std::mutex mtx;
    std::map<std::string, Job> jobs;          // id -> Job（map 节点稳定，可安全取指针）
    std::atomic<bool> realtime_stop{false};
    std::string realtime_url;
    std::thread realtime_thread;
    std::atomic<int> job_seq{0};
    int realtime_events = 0;
};

// 注册所有 /api 路由与首页
void register_console_routes(WebServer& s, ConsoleContext& ctx);

// 用当前配置连接 HA（connect 路由与自动预置共用）
bool ha_try_connect(ConsoleContext& ctx);

// 启动自动预置：已配置好就直接连接；没配 base 就扫局域网发现并写回 config.toml。
// 内部起后台线程，立即返回。
void console_autopreset(ConsoleContext& ctx);

// 在默认浏览器打开控制台页面
void open_browser(const std::string& url);

}  // namespace xc
