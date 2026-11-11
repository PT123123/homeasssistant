// 控制台仪表盘页面（单页 vanilla JS，深色主题，对齐手机 App 的摄像头 + 设备控制）。
// 作为字符串嵌入二进制，运行时由 WebServer 在 GET / 返回，无需任何外部资源。
#pragma once
#include <string>

namespace xc {
extern const char* DASHBOARD_HTML;
}  // namespace xc
