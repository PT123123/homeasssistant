#include "framesource.h"

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <iostream>
#include <sstream>

#include "util.h"

namespace xc {

#ifdef _WIN32
#define XC_POPEN _popen
#define XC_PCLOSE _pclose
#define XC_DEVNULL "2>NUL"
#else
#define XC_POPEN popen
#define XC_PCLOSE pclose
#define XC_DEVNULL "2>/dev/null"
#endif

static std::string quote_arg(const std::string& s) {
    std::string out = "\"";
    for (char c : s) {
        if (c == '"') out += '\\';
        out += c;
    }
    out += "\"";
    return out;
}

bool FrameSource::open(const Options& opt) {
    close();
    opt_ = opt;
    index_ = 0;
    if (opt_.input.empty()) return false;
    bool is_rtsp = starts_with(lower(opt_.input), "rtsp://");
    if (!is_rtsp && !is_file(opt_.input)) return false;
    opt_.realtime = opt_.realtime || is_rtsp;

    std::ostringstream cmd;
    cmd << quote_arg(opt_.ffmpeg) << " -hide_banner -loglevel error -nostdin ";
    // 只解 I 帧：解码量降到 1/N GOP，批量粗扫可快一个数量级。
    // 必须放在 -i 之前（输入级选项）；实时流不用（要保持低延迟）。
    if (opt_.keyframes_only && !is_rtsp) cmd << "-skip_frame nokey ";
    if (is_rtsp) cmd << "-rtsp_transport tcp ";
    cmd << "-i " << quote_arg(opt_.input) << " ";
    cmd << "-vf " << quote_arg("fps=" + std::to_string(opt_.fps) +
                               ",scale=" + std::to_string(opt_.width) + ":" +
                               std::to_string(opt_.height) + ",format=gray") << " ";
    cmd << "-f rawvideo -pix_fmt gray pipe:1";
    bool debug = std::getenv("XC_DEBUG") != nullptr;
    if (!debug) cmd << " " XC_DEVNULL;
    // Windows 的 _popen -> cmd.exe /c：整条命令必须以引号开头时会被当成「带引号的程序名」，
    // 需再包一层引号，cmd 去掉外层后才会按正常命令行解析（微软 /S 规则）。
#ifdef _WIN32
    std::string full = "\"" + cmd.str() + "\"";
#else
    std::string full = cmd.str();
#endif
    if (debug) std::cerr << "[xc] cmd: " << full << "\n";

    pipe_ = XC_POPEN(full.c_str(), "rb");
    if (!pipe_) return false;
    // 一帧只有 W*H 字节（160x90 ≈ 14 KB），FILE* 默认 4~8 KB 缓冲会频繁陷入读系统调用；
    // 给 1 MB 缓冲让解码进程整块吐帧，减少 Windows 管道往返。
    std::setvbuf(pipe_, nullptr, _IOFBF, 1 << 20);
    buf_.assign(static_cast<size_t>(opt_.width) * opt_.height, 0);
    return true;
}

bool FrameSource::next(Frame& out) {
    if (!pipe_ || buf_.empty()) return false;
    size_t need = buf_.size();
    size_t got = std::fread(buf_.data(), 1, need, pipe_);
    if (got != need) {
        if (std::getenv("XC_DEBUG"))
            std::cerr << "[xc] short frame at #" << index_ << ": got=" << got
                      << " need=" << need << "\n";
        return false;  // EOF 或半帧，直接结束
    }

    double offset = static_cast<double>(index_) / std::max(0.01, opt_.fps);
    out.gray = buf_;
    out.width = opt_.width;
    out.height = opt_.height;
    out.offset_sec = offset;
    out.epoch = opt_.realtime ? now_epoch() : opt_.start_epoch + offset;
    out.index = index_;
    ++index_;
    return true;
}

void FrameSource::close() {
    if (pipe_) {
        XC_PCLOSE(pipe_);
        pipe_ = nullptr;
    }
}

#undef XC_POPEN
#undef XC_PCLOSE
#undef XC_DEVNULL

}  // namespace xc
