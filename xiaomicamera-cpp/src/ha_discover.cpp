// 局域网发现 + TOML 持久化实现。Windows 用 Winsock，其他平台用 POSIX socket。
#include "ha_discover.h"

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <mutex>
#include <sstream>
#include <thread>

#include "util.h"

#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
#pragma comment(lib, "ws2_32.lib")
using sock_t = SOCKET;
static const sock_t XC_BAD_SOCK = INVALID_SOCKET;
static void xc_sock_init() {
    static bool done = false;
    if (!done) { WSADATA d; WSAStartup(MAKEWORD(2, 2), &d); done = true; }
}
static void xc_sock_cleanup() {}
static int xc_sock_close(sock_t s) { return closesocket(s); }
#else
#include <arpa/inet.h>
#include <fcntl.h>
#include <netdb.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <unistd.h>
using sock_t = int;
static const sock_t XC_BAD_SOCK = -1;
static void xc_sock_init() {}
static void xc_sock_cleanup() {}
static int xc_sock_close(sock_t s) { return close(s); }
#endif

namespace xc {

namespace {

// 连接到 host:port，带超时。成功返回 socket，失败返回 XC_BAD_SOCK。
sock_t try_connect(const std::string& host, int port, int timeout_ms) {
    addrinfo hints{};
    hints.ai_family = AF_INET;
    hints.ai_socktype = SOCK_STREAM;
    addrinfo* res = nullptr;
    char port_s[16];
    std::snprintf(port_s, sizeof(port_s), "%d", port);
    if (getaddrinfo(host.c_str(), port_s, &hints, &res) != 0 || !res) return XC_BAD_SOCK;

    sock_t s = socket(res->ai_family, res->ai_socktype, res->ai_protocol);
    if (s == XC_BAD_SOCK) { freeaddrinfo(res); return XC_BAD_SOCK; }

#ifdef _WIN32
    // 非阻塞 connect + select 超时
    u_long nb = 1;
    ioctlsocket(s, FIONBIO, &nb);
#else
    int fl = fcntl(s, F_GETFL, 0);
    fcntl(s, F_SETFL, fl | O_NONBLOCK);
#endif
    int rc = connect(s, res->ai_addr, (int)res->ai_addrlen);
    bool ok = (rc == 0);
    if (!ok) {
        fd_set w; FD_ZERO(&w); FD_SET(s, &w);
        timeval tv{timeout_ms / 1000, (timeout_ms % 1000) * 1000};
#ifdef _WIN32
        ok = select(0, nullptr, &w, nullptr, &tv) > 0;
#else
        ok = select(s + 1, nullptr, &w, nullptr, &tv) > 0;
#endif
        // 再确认 SO_ERROR
        if (ok) {
            int err = 0; socklen_t el = sizeof(err);
            getsockopt(s, SOL_SOCKET, SO_ERROR, (char*)&err, &el);
            ok = (err == 0);
        }
    }
    freeaddrinfo(res);
    if (!ok) { xc_sock_close(s); return XC_BAD_SOCK; }
    return s;
}

// 端口通之后做一次 HTTP 探测，判断是否是 Home Assistant。
// HA 的 /api/ 未带认证固定返回 401，这是可靠特征。
bool probe_is_ha(const std::string& host, int /*port*/, sock_t s) {
    std::string req = "GET /api/ HTTP/1.0\r\nHost: " + host + "\r\n\r\n";
    if (send(s, req.c_str(), (int)req.size(), 0) < 0) return false;
    char buf[512] = {0};
    fd_set r; FD_ZERO(&r); FD_SET(s, &r);
    timeval tv{2, 0};
#ifdef _WIN32
    if (select(0, &r, nullptr, nullptr, &tv) <= 0) return false;
#else
    if (select(s + 1, &r, nullptr, nullptr, &tv) <= 0) return false;
#endif
    int n = recv(s, buf, sizeof(buf) - 1, 0);
    if (n <= 0) return false;
    std::string resp(buf, (size_t)n);
    return resp.find(" 401") != std::string::npos;   // "HTTP/1.1 401 Unauthorized"
}

}  // namespace

std::string local_subnet_prefix() {
    xc_sock_init();
    // UDP connect 技巧：不发包也能拿到路由选出的本机 IP
    sock_t s = socket(AF_INET, SOCK_DGRAM, 0);
    if (s == XC_BAD_SOCK) return "";
    sockaddr_in dst{};
    dst.sin_family = AF_INET;
    dst.sin_port = htons(53);
    inet_pton(AF_INET, "8.8.8.8", &dst.sin_addr);
    std::string out;
    if (connect(s, (sockaddr*)&dst, sizeof(dst)) == 0) {
        sockaddr_in local{};
#ifdef _WIN32
        int len = sizeof(local);
#else
        socklen_t len = sizeof(local);
#endif
        if (getsockname(s, (sockaddr*)&local, &len) == 0) {
            char ip[INET_ADDRSTRLEN] = {0};
            if (inet_ntop(AF_INET, &local.sin_addr, ip, sizeof(ip))) {
                std::string full = ip;
                // "192.168.1.23" -> "192.168.1"
                size_t last_dot = full.rfind('.');
                if (last_dot != std::string::npos) out = full.substr(0, last_dot);
            }
        }
    }
    xc_sock_close(s);
    return out;
}

std::vector<HaCandidate> ha_discover_lan(const std::string& prefix_in,
                                         int port, int timeout_ms) {
    xc_sock_init();
    std::string prefix = prefix_in.empty() ? local_subnet_prefix() : prefix_in;
    std::vector<HaCandidate> out;
    if (prefix.empty()) return out;

    // 1) 先探测本网段（并发 64 路）
    // 2) 连通的做 HA 特征探测；只把确认是 HA 的放进候选
    std::vector<std::string> hosts;
    for (int i = 1; i <= 254; ++i)
        hosts.push_back(prefix + "." + std::to_string(i));

    std::mutex res_mtx;
    size_t idx = 0;
    auto worker = [&]() {
        for (;;) {
            size_t i;
            {
                std::lock_guard<std::mutex> lk(res_mtx);
                if (idx >= hosts.size()) return;
                i = idx++;
            }
            sock_t s = try_connect(hosts[i], port, timeout_ms);
            if (s == XC_BAD_SOCK) continue;
            bool is_ha = probe_is_ha(hosts[i], port, s);
            xc_sock_close(s);
            if (!is_ha) continue;
            std::lock_guard<std::mutex> lk(res_mtx);
            HaCandidate c;
            c.host = hosts[i];
            c.port = port;
            c.base = "http://" + hosts[i] + ":" + std::to_string(port);
            c.hint = "/api/ 返回 401（Home Assistant 特征）";
            out.push_back(c);
        }
    };
    unsigned nthreads = std::min<size_t>(64, std::max(1u, std::thread::hardware_concurrency() * 4));
    std::vector<std::thread> pool;
    for (unsigned t = 0; t < nthreads; ++t) pool.emplace_back(worker);
    for (auto& th : pool) th.join();
    xc_sock_cleanup();
    return out;
}

bool toml_set_value(const std::string& path, const std::string& section,
                    const std::string& key, const std::string& raw_value) {
    std::ifstream in(path);
    if (!in) return false;
    std::vector<std::string> lines;
    std::string line;
    while (std::getline(in, line)) lines.push_back(line);
    in.close();

    std::string sect = "[" + section + "]";
    bool in_section = false, found_section = false, replaced = false;
    // 找到段内同名键行替换；段不存在则追加
    for (std::string& l : lines) {
        std::string t = trim(l);
        if (t.empty() || t[0] == '#') continue;
        if (t[0] == '[') {
            if (in_section) break;          // 已离开目标段且未替换 → 插入点在上一段末尾
            in_section = (t.rfind(sect, 0) == 0);
            if (in_section) found_section = true;
            continue;
        }
        if (!in_section) continue;
        size_t eq = t.find('=');
        if (eq == std::string::npos) continue;
        std::string k = trim(t.substr(0, eq));
        if (k == key) {
            l = key + " = " + raw_value;
            replaced = true;
        }
    }
    if (!replaced) {
        std::string newline = key + " = " + raw_value;
        if (found_section) {
            // 插到段头之后（先找到段位置的下一行，跳过注释）
            bool passed = false;
            for (size_t i = 0; i < lines.size(); ++i) {
                std::string t = trim(lines[i]);
                if (!passed && t.rfind(sect, 0) == 0) { passed = true; continue; }
                if (passed) {
                    lines.insert(lines.begin() + i, newline);
                    break;
                }
            }
            if (!passed) lines.push_back(newline);
        } else {
            if (!lines.empty() && !lines.back().empty()) lines.push_back("");
            lines.push_back(sect);
            lines.push_back(newline);
        }
    }
    std::ofstream of(path, std::ios::binary | std::ios::trunc);
    if (!of) return false;
    for (size_t i = 0; i < lines.size(); ++i) {
        of << lines[i];
        if (i + 1 < lines.size()) of << "\n";
    }
    return true;
}

}  // namespace xc
