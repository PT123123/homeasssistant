// 用 ffmpeg 子进程把「文件或 RTSP」解码成固定尺寸的 raw 灰度帧。
// 这样 C++ 侧不需要 OpenCV / 任何第三方库；Windows 与 Linux 同一套代码。
#pragma once
#include <cstdint>
#include <cstdio>
#include <string>
#include <vector>

namespace xc {

struct Frame {
    std::vector<uint8_t> gray;   // width * height，单通道
    int width = 0;
    int height = 0;
    double epoch = 0;            // 绝对时间（本地墙钟，秒）
    double offset_sec = 0;       // 在源录像内的秒数
    long index = 0;
};

class FrameSource {
public:
    struct Options {
        std::string input;            // 本地文件路径或 rtsp://...
        std::string ffmpeg = "ffmpeg";
        double fps = 2.0;
        int width = 160;
        int height = 90;
        double start_epoch = 0;      // 文件模式：录像起始绝对时间
        bool realtime = false;       // RTSP：每帧取墙钟时间
        bool keyframes_only = false; // 只解关键帧（-skip_frame nokey）：粗扫提速用
    };

    ~FrameSource() { close(); }
    bool open(const Options& opt);
    bool next(Frame& out);
    void close();
    const Options& options() const { return opt_; }
    long frames_read() const { return index_; }

private:
    Options opt_;
    FILE* pipe_ = nullptr;
    long index_ = 0;
    std::vector<uint8_t> buf_;
};

}  // namespace xc
