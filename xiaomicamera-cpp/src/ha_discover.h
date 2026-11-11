// Home Assistant 局域网自动发现 + config.toml 持久化。
// 选址方式：获取本机 IP 推导所在子网，并发扫描 8123 端口，
// 对连通主机做 HTTP 特征探测（HA 的 /api/ 未认证固定返回 401），不写死任何 IP。
#pragma once
#include <string>
#include <vector>

namespace xc {

struct HaCandidate {
    std::string host;   // 192.168.1.23
    int port = 8123;
    std::string base;   // http://192.168.1.23:8123（无末尾斜杠）
    std::string hint;   // 识别依据说明
};

// 取本机对外 IP 所在的 /24 网段前缀，例如 "192.168.1"。失败返回空串。
std::string local_subnet_prefix();

// 扫描子网内所有主机的 8123 端口并探测 HA 特征，返回候选列表。
//   prefix : 网段前缀，如 "192.168.1"；空 = 自动取本机所在子网
//   port   : HA 端口，默认 8123
//   timeout_ms : 单主机连接超时（总耗时约 timeout_ms × 主机数 / 并发数）
std::vector<HaCandidate> ha_discover_lan(const std::string& prefix = "",
                                         int port = 8123, int timeout_ms = 350);

// 把一个键写回 TOML 文件的指定段（保留其余内容与注释）。
// raw_value 须已带语法形式：字符串自带引号、布尔 true/false、数字。
// 段不存在时追加到文件末尾。返回是否成功。
bool toml_set_value(const std::string& path, const std::string& section,
                    const std::string& key, const std::string& raw_value);

}  // namespace xc
