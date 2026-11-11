// HA webhook 上传器：Windows 用 WinHTTP，其他平台回退到 curl 子进程。
#include "ha_upload.h"

#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <sstream>
#include <string>

#include "util.h"

#ifdef _WIN32
#include <windows.h>
#include <winhttp.h>
#pragma comment(lib, "winhttp.lib")
#endif

namespace xc {

static std::string num4(double v) {
    char b[32];
    std::snprintf(b, sizeof(b), "%.4f", v);
    return b;
}

std::string ha_payload(const std::string& device, const MotionEvent& ev) {
    std::ostringstream o;
    o << "{"
      << "\"type\":\"motion_event\","
      << "\"device\":" << json_quote(device) << ","
      << "\"event\":{"
      << "\"start\":" << json_quote(fmt_hms(ev.start)) << ","
      << "\"end\":" << json_quote(fmt_hms(ev.end)) << ","
      << "\"seconds\":" << static_cast<int>(std::llround(ev.duration())) << ","
      << "\"peak\":" << num4(ev.peak) << ","
      << "\"region\":" << json_quote(ev.zone()) << ","
      << "\"label\":\"motion\""
      << "}}";
    return o.str();
}

bool ha_parse_url(const std::string& u, std::string& host, int& port, std::string& path,
                  bool& secure) {
    host.clear(); port = 0; path = "/"; secure = false;
    size_t idx = u.find("://");
    if (idx == std::string::npos) return false;
    std::string scheme = lower(u.substr(0, idx));
    std::string rest = u.substr(idx + 3);
    secure = (scheme == "https");
    size_t slash = rest.find('/');
    std::string authority = (slash == std::string::npos) ? rest : rest.substr(0, slash);
    path = (slash == std::string::npos) ? "/" : rest.substr(slash);
    size_t colon = authority.find(':');
    host = (colon == std::string::npos) ? authority : authority.substr(0, colon);
    if (colon != std::string::npos) port = std::atoi(authority.substr(colon + 1).c_str());
    if (port == 0) port = secure ? 443 : 80;
    return !host.empty();
}

#ifdef _WIN32
static std::wstring to_wide(const std::string& s) {
    if (s.empty()) return L"";
    int n = MultiByteToWideChar(CP_UTF8, 0, s.c_str(), -1, nullptr, 0);
    if (n <= 0) return L"";
    std::wstring w(static_cast<size_t>(n - 1), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.c_str(), -1, &w[0], n);
    return w;
}

static bool winhttp_post(const std::string& url, const std::string& body,
                         std::string& status_out) {
    status_out.clear();
    std::string host, path; int port = 0; bool secure = false;
    if (!ha_parse_url(url, host, port, path, secure)) { status_out = "bad-url"; return false; }

    HINTERNET hS = WinHttpOpen(L"xc-ha/1.0", WINHTTP_ACCESS_TYPE_NO_PROXY, NULL, NULL, 0);
    if (!hS) { status_out = "open-fail"; return false; }
    HINTERNET hC = WinHttpConnect(hS, to_wide(host).c_str(), static_cast<INTERNET_PORT>(port), 0);
    if (!hC) { WinHttpCloseHandle(hS); status_out = "connect-fail"; return false; }
    DWORD flags = secure ? WINHTTP_FLAG_SECURE : 0;
    HINTERNET hR = WinHttpOpenRequest(hC, L"POST", to_wide(path).c_str(), NULL, NULL, NULL, flags);
    if (!hR) { WinHttpCloseHandle(hC); WinHttpCloseHandle(hS); status_out = "req-fail"; return false; }
    if (secure) {
        // 局域网 HA 常自签/内网域名，放宽证书校验；仅用于本地上报，不涉及公网凭据
        DWORD sec = SECURITY_FLAG_IGNORE_CERT_CN_INVALID |
                    SECURITY_FLAG_IGNORE_CERT_DATE_INVALID | SECURITY_FLAG_IGNORE_UNKNOWN_CA;
        WinHttpSetOption(hR, WINHTTP_OPTION_SECURITY_FLAGS, &sec, sizeof(sec));
    }
    std::wstring hdr = L"Content-Type: application/json\r\n";
    BOOL ok = WinHttpSendRequest(hR, hdr.c_str(), (DWORD)-1L,
                                 (LPVOID)body.data(), (DWORD)body.size(), (DWORD)body.size(), 0);
    if (ok) ok = WinHttpReceiveResponse(hR, NULL);
    DWORD status = 0; DWORD sl = sizeof(status);
    if (ok) WinHttpQueryHeaders(hR, WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
                                 NULL, &status, &sl, NULL);
    status_out = std::to_string(status);
    bool good = (status >= 200 && status < 300);
    WinHttpCloseHandle(hR); WinHttpCloseHandle(hC); WinHttpCloseHandle(hS);
    return good;
}
#else
static bool curl_post(const std::string& url, const std::string& body, std::string& status_out) {
    status_out.clear();
    // 把 body 写临时文件，curl -d @file 避免 shell 转义
    std::string tmp = std::tmpnam(nullptr);
    FILE* f = std::fopen(tmp.c_str(), "wb");
    if (!f) return false;
    std::fwrite(body.data(), 1, body.size(), f);
    std::fclose(f);
    std::string cmd = "curl -sS --max-time 5 -o /dev/null -w '%{http_code}' -X POST "
                      "-H 'Content-Type: application/json' -d @" + tmp + " '" + url + "' 2>/dev/null";
    FILE* p = popen(cmd.c_str(), "r");
    bool good = false;
    if (p) {
        char buf[16] = {0};
        if (std::fgets(buf, sizeof(buf), p)) status_out = buf;
        int rc = pclose(p);
        (void)rc;
    }
    std::remove(tmp.c_str());
    int code = std::atoi(status_out.c_str());
    good = (code >= 200 && code < 300);
    return good;
}
#endif

bool ha_push_json(const std::string& url, const std::string& json) {
    if (url.empty()) return false;
#ifdef _WIN32
    std::string st;
    return winhttp_post(url, json, st);
#else
    std::string st;
    return curl_post(url, json, st);
#endif
}

bool ha_push_event(const HaConfig& cfg, const MotionEvent& ev) {
    if (!cfg.enabled || cfg.url.empty()) return false;
    return ha_push_json(cfg.url, ha_payload(cfg.device, ev));
}

}  // namespace xc
