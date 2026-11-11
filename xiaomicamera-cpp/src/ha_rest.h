// Home Assistant REST 客户端：连接 HA、列出实体、调用设备服务。
// 零第三方依赖：Windows 走系统 WinHTTP，其他平台回退到 curl 子进程。
// 与 ha_upload 的区别：这里走 HA 的 REST API（带 Bearer 令牌），不是 webhook。
#pragma once
#include <string>

namespace xc {

// 对 HA base 地址发起 GET / POST。base 形如 "http://192.168.1.20:8123"（无末尾斜杠）。
// path 形如 "/api/states"。token 为长期访问令牌（Bearer）。
// 成功返回 true 时 out_status 为 HTTP 状态码（2xx 视为成功），out_body 为响应体。
bool ha_rest_get(const std::string& base, const std::string& token, const std::string& path,
                 std::string& out_body, int& out_status);
bool ha_rest_post(const std::string& base, const std::string& token, const std::string& path,
                  const std::string& body, std::string& out_body, int& out_status);

}  // namespace xc
