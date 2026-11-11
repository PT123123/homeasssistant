// HTTP 服务器实现（Winsock / POSIX 双实现）
#include "webserver.h"

#include <algorithm>
#include <cstring>
#include <sstream>
#include <string>

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif

#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
#pragma comment(lib, "ws2_32.lib")
using socket_t = SOCKET;
static const socket_t XC_INVALID_SOCKET = INVALID_SOCKET;
#else
#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <unistd.h>
using socket_t = int;
static const int XC_INVALID_SOCKET = -1;
#endif

namespace xc {

WebServer::WebServer() {
#ifdef _WIN32
    WSADATA wsa;
    WSAStartup(MAKEWORD(2, 2), &wsa);
#endif
}

WebServer::~WebServer() {
    stop();
#ifdef _WIN32
    WSACleanup();
#endif
}

void WebServer::route(const std::string& prefix, HttpHandler handler) {
    routes_.emplace_back(prefix, std::move(handler));
}

HttpResponse WebServer::json(const std::string& body, int code) {
    HttpResponse r;
    r.code = code;
    r.content_type = "application/json; charset=utf-8";
    r.body = body;
    return r;
}
HttpResponse WebServer::html(const std::string& body) {
    HttpResponse r;
    r.code = 200;
    r.content_type = "text/html; charset=utf-8";
    r.body = body;
    return r;
}
HttpResponse WebServer::text(const std::string& body) {
    HttpResponse r;
    r.code = 200;
    r.content_type = "text/plain; charset=utf-8";
    r.body = body;
    return r;
}

void WebServer::parse_query(const std::string& q, std::map<std::string, std::string>& out) {
    if (q.empty()) return;
    std::stringstream ss(q);
    std::string pair;
    while (std::getline(ss, pair, '&')) {
        size_t eq = pair.find('=');
        if (eq == std::string::npos) {
            out[pair] = "";
        } else {
            std::string k = pair.substr(0, eq);
            std::string v = pair.substr(eq + 1);
            // 最基础的解码：+ -> 空格
            for (char& c : v) if (c == '+') c = ' ';
            out[k] = v;
        }
    }
}

int WebServer::start(int port) {
    stop();
    int try_port = (port > 0) ? port : 7788;
    for (int attempt = 0; attempt < 20; ++attempt) {
        socket_t s = socket(AF_INET, SOCK_STREAM, 0);
        if (s == XC_INVALID_SOCKET) break;
        int opt = 1;
#ifdef _WIN32
        setsockopt(s, SOL_SOCKET, SO_REUSEADDR, (const char*)&opt, sizeof(opt));
#else
        setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &opt, sizeof(opt));
#endif
        sockaddr_in addr{};
        addr.sin_family = AF_INET;
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);  // 仅本机
        addr.sin_port = htons(static_cast<uint16_t>(try_port));
        if (bind(s, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) == 0 &&
            listen(s, 16) == 0) {
            listen_sock_ = static_cast<int>(s);
            port_ = try_port;
            running_.store(true);
            thread_ = std::thread([this]() { loop(); });
            return port_;
        }
#ifdef _WIN32
        closesocket(s);
#else
        close(s);
#endif
        ++try_port;
    }
    return 0;
}

void WebServer::stop() {
    if (!running_.load()) return;
    running_.store(false);
    if (listen_sock_ != -1) {
#ifdef _WIN32
        closesocket(static_cast<socket_t>(listen_sock_));
#else
        close(listen_sock_);
#endif
        listen_sock_ = -1;
    }
    if (thread_.joinable()) thread_.join();
}

void WebServer::loop() {
    while (running_.load()) {
        socket_t c = accept(static_cast<socket_t>(listen_sock_), nullptr, nullptr);
        if (c == XC_INVALID_SOCKET) {
            if (!running_.load()) break;
            continue;
        }
        std::thread([this, c]() { handle_client(static_cast<int>(c)); }).detach();
    }
}

// 读取直到遇到 delimiter 或上限；返回是否找到 delimiter
static bool recv_until(socket_t s, std::string& buf, const std::string& delim, size_t max) {
    char ch;
    size_t dl = delim.size();
    while (buf.size() < max) {
        int n = recv(s, &ch, 1, 0);
        if (n <= 0) return false;
        buf.push_back(ch);
        if (buf.size() >= dl && buf.compare(buf.size() - dl, dl, delim) == 0) return true;
    }
    return false;
}

static std::string url_decode(const std::string& in) {
    std::string out;
    for (size_t i = 0; i < in.size(); ++i) {
        if (in[i] == '%' && i + 2 < in.size()) {
            int v = 0;
            std::sscanf(in.substr(i + 1, 2).c_str(), "%2x", &v);
            out.push_back(static_cast<char>(v));
            i += 2;
        } else if (in[i] == '+') {
            out.push_back(' ');
        } else {
            out.push_back(in[i]);
        }
    }
    return out;
}

void WebServer::handle_client(int csock) {
    socket_t s = static_cast<socket_t>(csock);
    std::string head;
    if (!recv_until(s, head, "\r\n\r\n", 1 << 20)) {
#ifdef _WIN32
        closesocket(s);
#else
        close(s);
#endif
        return;
    }
    // 解析请求行
    HttpRequest req;
    std::stringstream hs(head);
    std::string line;
    std::getline(hs, line);
    if (!line.empty() && line.back() == '\r') line.pop_back();
    std::stringstream ls(line);
    std::string path_raw;
    ls >> req.method >> path_raw;
    if (req.method.empty() || path_raw.empty()) {
#ifdef _WIN32
        closesocket(s);
#else
        close(s);
#endif
        return;
    }
    // 拆分 path / query
    size_t qpos = path_raw.find('?');
    std::string query;
    if (qpos != std::string::npos) {
        query = path_raw.substr(qpos + 1);
        path_raw = path_raw.substr(0, qpos);
    }
    req.path = url_decode(path_raw);
    parse_query(query, req.query);

    // 读取剩余请求头
    while (std::getline(hs, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        if (line.empty()) break;
        size_t c = line.find(':');
        if (c != std::string::npos) {
            std::string k = line.substr(0, c);
            std::string v = line.substr(c + 1);
            while (!v.empty() && (v[0] == ' ' || v[0] == '\t')) v.erase(0, 1);
            req.headers[k] = v;
        }
    }
    // 读取 body（若有 Content-Length）
    int content_len = 0;
    auto it = req.headers.find("Content-Length");
    if (it != req.headers.end()) content_len = std::atoi(it->second.c_str());
    if (content_len > 0) {
        std::string full = head;  // head 已包含头，但 body 还没读
        // head 已读到 \r\n\r\n；body 尚未读取
        size_t header_end = head.find("\r\n\r\n");
        std::string body;
        if (header_end != std::string::npos) body = head.substr(header_end + 4);
        while (static_cast<int>(body.size()) < content_len) {
            char buf[4096];
            int n = recv(s, buf, sizeof(buf), 0);
            if (n <= 0) break;
            body.append(buf, static_cast<size_t>(n));
        }
        req.body = body;
    }

    // 路由分发：取最先匹配的前缀
    HttpResponse resp;
    bool matched = false;
    for (auto& r : routes_) {
        if (req.path.compare(0, r.first.size(), r.first) == 0) {
            resp = r.second(req);
            matched = true;
            break;
        }
    }
    if (!matched) {
        resp = json("{\"error\":\"not found\"}", 404);
    }

    // 发送响应
    std::ostringstream out;
    out << "HTTP/1.1 " << resp.code << " ";
    switch (resp.code) {
        case 200: out << "OK"; break;
        case 201: out << "Created"; break;
        case 400: out << "Bad Request"; break;
        case 401: out << "Unauthorized"; break;
        case 404: out << "Not Found"; break;
        case 500: out << "Internal Server Error"; break;
        default: out << "OK"; break;
    }
    out << "\r\n";
    out << "Content-Type: " << resp.content_type << "\r\n";
    out << "Content-Length: " << resp.body.size() << "\r\n";
    out << "Connection: close\r\n";
    for (const auto& h : resp.extra_headers) out << h << "\r\n";
    out << "\r\n";
    out << resp.body;

    std::string data = out.str();
    send(s, data.data(), static_cast<int>(data.size()), 0);
#ifdef _WIN32
    closesocket(s);
#else
    close(s);
#endif
}

}  // namespace xc
