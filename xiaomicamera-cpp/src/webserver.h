// 极简 HTTP 服务器：零第三方依赖，系统 socket 库（Windows: ws2_32；其他: libc）。
// 线程每连接；前缀路由；支持 GET/POST，返回 HTML/JSON。仅供本机控制台使用。
#pragma once
#include <atomic>
#include <functional>
#include <map>
#include <string>
#include <thread>
#include <vector>

namespace xc {

struct HttpRequest {
    std::string method = "GET";
    std::string path = "/";
    std::string body;
    std::map<std::string, std::string> query;
    std::map<std::string, std::string> headers;
};

struct HttpResponse {
    int code = 200;
    std::string content_type = "text/plain; charset=utf-8";
    std::string body;
    std::vector<std::string> extra_headers;  // 形如 "Cache-Control: no-store"
};

using HttpHandler = std::function<HttpResponse(const HttpRequest&)>;

class WebServer {
public:
    WebServer();
    ~WebServer();

    // 注册路由：path 以 prefix 开头即命中（先注册先匹配）
    void route(const std::string& prefix, HttpHandler handler);

    // 在 127.0.0.1:port 启动；port<=0 时自动从 7788 起递增寻找空闲端口。
    // 返回实际监听端口，失败返回 0。
    int start(int port);
    void stop();
    int port() const { return port_; }
    bool running() const { return running_.load(); }

    // 构造一个 JSON 响应
    static HttpResponse json(const std::string& body, int code = 200);
    static HttpResponse html(const std::string& body);
    static HttpResponse text(const std::string& body);

private:
    void loop();
    void handle_client(int sockfd);
    static void parse_query(const std::string& q, std::map<std::string, std::string>& out);

    int port_ = 0;
    std::atomic<bool> running_{false};
    std::vector<std::pair<std::string, HttpHandler>> routes_;
    std::thread thread_;
    int listen_sock_ = -1;
};

}  // namespace xc
