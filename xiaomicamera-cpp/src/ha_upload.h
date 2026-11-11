// 把运动事件直接 POST 到 Home Assistant webhook。
// 零第三方依赖：Windows 走系统自带的 WinHTTP（winhttp.dll），其他平台回退到 curl 子进程。
// 这样电脑版彻底不需要 Python 桥接（原 ha_bridge.py 已成冗余）。
#pragma once
#include <string>

#include "analyzer.h"

namespace xc {

struct HaConfig {
    std::string url;          // 完整 webhook 地址，如 http://ha:8123/api/webhook/<ID>
    std::string device = "livingroom";
    bool enabled = false;
};

// 把事件序列化成与 xiaomi_camera 集成约定一致的 payload
std::string ha_payload(const std::string& device, const MotionEvent& ev);

// 发送一条原始 JSON 到 url，返回是否收到 2xx。失败仅打印，不抛异常。
bool ha_push_json(const std::string& url, const std::string& json);

// 便捷封装：未启用或 url 为空时直接返回 false
bool ha_push_event(const HaConfig& cfg, const MotionEvent& ev);

// 仅用于自检：解析 http(s)://host:port/path
bool ha_parse_url(const std::string& url, std::string& host, int& port,
                  std::string& path, bool& secure);

}  // namespace xc
