// HA REST 客户端实现
#include "ha_rest.h"

#include <cstdio>
#include <cstdlib>
#include <string>

#include "ha_upload.h"  // ha_parse_url
#include "util.h"

#ifdef _WIN32
#include <windows.h>
#include <winhttp.h>
#pragma comment(lib, "winhttp.lib")
#endif

namespace xc {

#ifdef _WIN32
static std::wstring to_wide(const std::string& s) {
    if (s.empty()) return L"";
    int n = MultiByteToWideChar(CP_UTF8, 0, s.c_str(), -1, nullptr, 0);
    if (n <= 0) return L"";
    std::wstring w(static_cast<size_t>(n - 1), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.c_str(), -1, &w[0], n);
    return w;
}

// 通用请求：method=GET/POST。body 仅 POST 使用。返回响应体。
static bool winhttp_request(const std::string& method, const std::string& url,
                            const std::string& token, const std::string& body,
                            std::string& out_body, int& out_status) {
    out_body.clear();
    out_status = 0;
    std::string host, path; int port = 0; bool secure = false;
    if (!ha_parse_url(url, host, port, path, secure)) return false;

    HINTERNET hS = WinHttpOpen(L"xc-ha-rest/1.0", WINHTTP_ACCESS_TYPE_NO_PROXY, NULL, NULL, 0);
    if (!hS) return false;
    HINTERNET hC = WinHttpConnect(hS, to_wide(host).c_str(), static_cast<INTERNET_PORT>(port), 0);
    if (!hC) { WinHttpCloseHandle(hS); return false; }
    DWORD flags = secure ? WINHTTP_FLAG_SECURE : 0;
    HINTERNET hR = WinHttpOpenRequest(hC, to_wide(method).c_str(), to_wide(path).c_str(),
                                     NULL, NULL, NULL, flags);
    if (!hR) { WinHttpCloseHandle(hC); WinHttpCloseHandle(hS); return false; }
    if (secure) {
        DWORD sec = SECURITY_FLAG_IGNORE_CERT_CN_INVALID |
                    SECURITY_FLAG_IGNORE_CERT_DATE_INVALID | SECURITY_FLAG_IGNORE_UNKNOWN_CA;
        WinHttpSetOption(hR, WINHTTP_OPTION_SECURITY_FLAGS, &sec, sizeof(sec));
    }

    // 构造请求头：Authorization + (POST 时) Content-Type
    std::wstring hdr = L"Authorization: Bearer " + to_wide(token) + L"\r\n";
    if (method == "POST") hdr += L"Content-Type: application/json\r\n";

    BOOL ok = WinHttpSendRequest(hR, hdr.c_str(), (DWORD)-1L,
                                 method == "POST" ? (LPVOID)body.data() : NULL,
                                 method == "POST" ? (DWORD)body.size() : 0,
                                 method == "POST" ? (DWORD)body.size() : 0, 0);
    if (ok) ok = WinHttpReceiveResponse(hR, NULL);
    if (ok) {
        DWORD status = 0, sl = sizeof(status);
        WinHttpQueryHeaders(hR, WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
                            NULL, &status, &sl, NULL);
        out_status = static_cast<int>(status);
        // 读取响应体
        DWORD avail = 0;
        while (WinHttpQueryDataAvailable(hR, &avail) && avail > 0) {
            std::string buf(static_cast<size_t>(avail), '\0');
            DWORD read = 0;
            if (!WinHttpReadData(hR, &buf[0], avail, &read) || read == 0) break;
            out_body.append(buf, 0, static_cast<size_t>(read));
        }
    }
    WinHttpCloseHandle(hR); WinHttpCloseHandle(hC); WinHttpCloseHandle(hS);
    return out_status >= 200 && out_status < 300;
}
#else
static bool curl_request(const std::string& method, const std::string& url,
                         const std::string& token, const std::string& body,
                         std::string& out_body, int& out_status) {
    out_body.clear();
    out_status = 0;
    std::string tmp;
    if (method == "POST") {
        tmp = std::tmpnam(nullptr);
        FILE* f = std::fopen(tmp.c_str(), "wb");
        if (!f) return false;
        std::fwrite(body.data(), 1, body.size(), f);
        std::fclose(f);
    }
    std::string cmd = "curl -sS --max-time 8 -w '\\n%{http_code}' -X " + method +
                      " -H 'Authorization: Bearer " + token + "'";
    if (method == "POST") cmd += " -H 'Content-Type: application/json' -d @" + tmp;
    cmd += " '" + url + "' 2>/dev/null";
    FILE* p = popen(cmd.c_str(), "r");
    bool good = false;
    if (p) {
        std::string all;
        char buf[1024];
        while (std::fgets(buf, sizeof(buf), p)) all += buf;
        pclose(p);
        // 最后一行是 http_code
        size_t nl = all.find_last_of('\n');
        if (nl != std::string::npos) {
            out_status = std::atoi(all.substr(nl + 1).c_str());
            out_body = all.substr(0, nl);
        }
    }
    if (!tmp.empty()) std::remove(tmp.c_str());
    good = (out_status >= 200 && out_status < 300);
    return good;
}
#endif

bool ha_rest_get(const std::string& base, const std::string& token, const std::string& path,
                 std::string& out_body, int& out_status) {
    if (base.empty()) return false;
    std::string url = base;
    if (!url.empty() && url.back() == '/') url.pop_back();
    url += path;
#ifdef _WIN32
    return winhttp_request("GET", url, token, "", out_body, out_status);
#else
    return curl_request("GET", url, token, "", out_body, out_status);
#endif
}

bool ha_rest_post(const std::string& base, const std::string& token, const std::string& path,
                  const std::string& body, std::string& out_body, int& out_status) {
    if (base.empty()) return false;
    std::string url = base;
    if (!url.empty() && url.back() == '/') url.pop_back();
    url += path;
#ifdef _WIN32
    return winhttp_request("POST", url, token, body, out_body, out_status);
#else
    return curl_request("POST", url, token, body, out_body, out_status);
#endif
}

}  // namespace xc
