# xiaomicamera-cpp — 电脑版的 C++ 实现（零第三方库、无 Python 运行时）

> 回答「电脑版能不能不用 Python、改用 C++ 做这件事」：**能，而且现在 C++ 已是电脑端主实现**。
> 原 Python 版 `xiaomicamera-pc/` 已归档到 `_archive/xiaomicamera-pc-20261111/`（压缩备份见
> `_archive/xiaomicamera-pc-backup-20261111.tar.gz`），不再参与日常构建；需要时从归档取回即可，
> 两者事件格式兼容、可并存对比。

## 设计：为什么不链接 OpenCV C++

Python 版靠 `numpy + opencv-python-headless`（可选 `onnxruntime`）。本机 vcpkg 的
`x64-windows` 里**没有 opencv**（只有 protobuf / absl 等），临时装 OpenCV 要下载编译，
而且会重新引入「需要运行时 DLL」的问题。

这里换了一条更干净的路：

```
录像文件 / RTSP  ──(ffmpeg 子进程)──>  raw 灰度帧（stdout 管道，固定 160×90）
                                      │
                          C++ 纯计算：帧差 / 亮度抑制 / ROI / 3×3 区域 / 事件状态机
                                      │
                          events_<日期>.jsonl → 深色 HTML 日报 + 回看索引
```

ffmpeg 用 `-vf fps=N,scale=W:H,format=gray -f rawvideo -pix_fmt gray pipe:1` 直接吐
定长字节流，C++ 每次 `fread(W*H)` 就是一帧，**不需要任何图像库、不需要 JPEG/视频解码库**。
结果是一个约 630 KB 的独立 exe，运行时只需要系统里能找到 `ffmpeg` / `ffprobe`。

## 编译

本机已验证（MinGW g++ 13.2 + CMake 4.4 + Ninja）：

```bash
cd xiaomicamera-cpp
cmake -S . -B build -G Ninja -DCMAKE_CXX_COMPILER=g++ -DCMAKE_BUILD_TYPE=Release
cmake --build build
./build/xiaomicamera-cpp.exe --selftest
```

MSVC 也可用：`CMakeLists.txt` 已配 `/utf-8`，装好 VS 的「C++ 桌面开发」工作负载后
用 `-G "Visual Studio 17 2022" -A x64` 即可。**本机目前 `cl.exe` 不存在**（VS 2022
Community 目录在，但 C++ 工具链未装全），所以本次只用 MinGW 编译验证。

源码：`src/util.*`（TOML / JSON / 时间 / 路径）、`src/framesource.*`（ffmpeg 管道）、
`src/analyzer.*`（运动分析）、`src/store.*`（事件 / 日报 / 索引 / 去重）、`src/main.cpp`（CLI）。
C++17，纯标准库。

## 用法

```bash
EXE=build/xiaomicamera-cpp.exe

# 1) 单个录像（离线，不需要账号、不需要网络）
$EXE --source "D:/camera/20261110_103000.mp4" --out out

# 2) 实时 RTSP（go2rtc 转出来的本地流）
$EXE --source "rtsp://127.0.0.1:8554/livingroom" --out out --max-seconds 3600

# 3) 存量目录：扫一遍 / 常驻轮询
$EXE --folder-once  --dir "D:/camera" --out out
$EXE --folder-watch --dir "D:/camera" --out out

# 4) 其它
$EXE --selftest                 # 34 项纯逻辑断言，不需要 ffmpeg
$EXE --folder-once --dir ... --dry-run    # 只列候选文件
$EXE --folder-once --dir ... --force      # 重跑已处理文件（先撤旧事件，不重复）

# 5) 直推 Home Assistant（内置 WinHTTP，无需 Python / ha_bridge.py）
$EXE --source x.mp4 --out out --ha-url "http://<HA>:8123/api/webhook/<ID>" --ha-device livingroom --ha-push
$EXE --source x.mp4 --out out --ha-url "..." --ha-dry-run   # 只打印 payload，不发送

# 6) 周报 + 事件片段抽取（ffmpeg 流拷贝，失败自动转重编码）
$EXE --out out --report-week 7        # 生成 reports/week_7.html（可独立运行）
$EXE --out out --extract-clips        # 把每个带源文件的事件切成 clips/<日期>_<时间>.mp4（可独立运行）
```

常用覆盖参数：`--config`、`--fps`、`--width`、`--ffmpeg <path>`、`--out`。
数据写在 `--out` 指定的目录下（`data/events/*.jsonl`、`data/folderwatch/processed.json`、
`reports/report_<日期>.html`、`reports/index_<日期>.md`），**不会写进 Python 版的数据目录**。

源文件一律只读：不改名、不移动、不删除；目录递归上限 6 层 / 500 文件，
单轮最多 `max_files_per_run` 个，按「文件名 / 日期+小时目录」还原录像起始时间，
解析不到才用 `mtime - 时长` 倒推。

## 与 Python 版逐项对照

| 能力 | `xiaomicamera-pc/`（Python） | `xiaomicamera-cpp/` |
|---|---|---|
| 实时 RTSP 取流 | OpenCV `VideoCapture` | ffmpeg 子进程 raw gray 管道 |
| 存量文件 / 文件夹只读扫描 | `folderwatch.py` | `--source` / `--folder-once` / `--folder-watch` |
| 运动检测 | MOG2 + KNN + 帧差三者集成 | 单帧差 + 亮度跳变抑制 + 全画面变化抑制 |
| ROI（include / exclude） | ✅ | ✅ |
| 3×3 区域 + 质心轨迹 | ✅ | ✅ |
| 事件状态机（最短时长 / 静止超时 / 峰值） | ✅ | ✅ |
| 事件 JSONL 字段 | ✅ | **完全一致**，另加 `source`、`clip_offset_sec` |
| 深色 HTML 日报（摘要 / 24h 分布 / 明细） | ✅ | ✅（更精简，无缩略图） |
| 回看索引 `index_<日期>.md` | ✅ | ✅ |
| `processed.json` 去重 + 重跑撤旧事件 | ✅ | ✅ |
| 光流 Farneback / 8 方向标注 | ✅ | ❌ `motion_dir="无"`、`mean_flow=0` |
| ORB 相机运动判别（云台转动） | ✅ | ❌ 用「全画面变化比例」近似 |
| YOLO ONNX / Haar 目标标签 | ✅ | ❌ `labels=["motion"]` |
| 热力图 / 关键帧缩略图 | ✅ | ❌ |
| 事件录像片段抽取（`--extract-clips`） | ❌ | ✅ ffmpeg 流拷贝，失败自动转重编码 |
| 周报 HTML（`--report-week`） | ✅ | ✅ `week_N.html` |
| HA 原生上报 | `ha_bridge.py`（需 Python 运行时） | ✅ 内置 WinHTTP（系统库，无运行时依赖） |
| 基准脚本、设备探测、`checks.py` | ✅ | ❌ |
| 运行时依赖 | Python 3.13 + numpy + opencv (+可选 onnxruntime) | 只要 `ffmpeg` / `ffprobe` |
| 产物 | 源码 + pip 环境 | 单个 ~630 KB exe |

**事件格式兼容**：C++ 输出的字段名与 Python 版 `baseline_events.jsonl` 逐一对齐，
`ha_bridge.py` 能读的格式 C++ 同样能发。区别在于——**C++ 已内置 HA 上报**
（`--ha-url` + `--ha-push`，走系统 `winhttp.dll`，零运行时依赖），不再需要 Python 桥接。
两端可以并存，也可以一个跑实时、一个跑存量。

## 还没移植的部分，怎么补

C++ 版刻意只覆盖「运动级别」分析——这也是原项目 `requirements.txt` 里写的
「只做运动/事件级别的本地分析，零模型下载」那一档。若要补齐高级特性，两条路：

1. **引入 OpenCV C++**：`vcpkg install opencv:x64-windows`，把 `MOG2` / `calcOpticalFlowFarneback` /
   `ORB` 用 `cv::` 重写（约 +800 行），YOLO 再接 ONNX Runtime C API。代价：运行时要带
   `opencv_world*.dll` + `onnxruntime.dll`，失去「单文件 exe」这个好处。
2. **保留 Python 版跑重活**：C++ 版做常驻实时采集（省 CPU、免 Python 运行时），
   Python 版（已归档在 `_archive/xiaomicamera-pc-20261111/`）按需跑 `--folder-once` 做带光流/ONNX 的精细复盘；
   两边事件格式相同，按 `device + start + end` 在 HA 侧去重即可。这是当前更推荐的组合。

## 验证记录（2026-11-11）

- `cmake --build` 一次通过；`--selftest` **34/34 通过**（时间解析、JSON、3×3 区域、
  事件状态机、亮度抑制、全局运动抑制、落盘/撤旧/日报/去重 + 新增：HA payload 字段、
  URL 解析 http/https/异常、周报与片段抽取命令的命令行守卫）。
- 真实录像端到端：`--source` 出事件 → `--report-week 7` 独立生成 `week_7.html` →
  `--extract-clips` 独立把事件切成 `clips/<日期>_<时间>.mp4`（ffmpeg 流拷贝成功）。
- `--ha-url` + `--ha-push` 走 WinHTTP 直推，与 `xiaomi_camera` 的 `motion_event` webhook
  字段逐一对齐（`start/end` 用 `fmt_hms`、`seconds` 取整、`peak` 4 位、`region` 取 `zone()`、`label:"motion"`）。
- 合成录像（静止 3s → 移动方块 5s → 静止，`20261110_103000.mp4`）：
  - 单文件模式 → 1 个事件 `10:30:03–10:30:08` / 5.5s / 10 帧 / `clip_offset_sec=3.0` / 区域「左中」；
  - 文件夹模式 → 同上，第 2 次运行 `processed 0 file(s)`（去重生效），
    `--force` 重跑后事件数仍为 1（撤旧生效）；
  - 日报 HTML、回看索引、processed.json 均生成且内容正确；
  - 逐字段与 Python 版 `bench/baseline_events.jsonl` 比对，必需字段 **零缺失**。
- RTSP：本地 go2rtc 上用同一条 ffmpeg 命令直连取到 raw gray 帧（`28800` 字节），
  证明取帧命令与 `-rtsp_transport tcp` 配置正确；C++ 在流不可用时按
  `reconnect_delay_sec` 正常重连。**未做真实摄像头长流压测**——本机两种自建循环 RTSP
  测试源都没稳定起来（go2rtc 不接受 `-stream_loop` 写法、ffmpeg `-rtsp_flags listen`
  端口未监听），这一项留待接真实摄像头时验证。

## 实现中踩到并修掉的坑

1. **Windows `_popen` 的 cmd.exe 引号规则**：命令以 `"ffmpeg"` 开头会被 cmd 当成
   「带引号的程序名」，整条解析错乱（报 `'ffmpeg" -hide_banner ...' is not recognized`）。
   解法是把整条命令再包一层双引号，cmd 去掉外层后才按正常命令行解析。
2. **去重签名别用 `file_clock` tick**：Windows 上以 1601 为纪元，数值超过 2^53，
   写进自研 JSON 的 `double` 再读回来精度丢失 → 每次比较都不等 → 去重永久失效。
   改用 `Unix epoch 毫秒`（约 1.7e12，double 可精确往返）。
3. **帧宽高要随帧传递**：靠缓冲区大小反推尺寸需要假设长宽比，容易埋雷；
   `Frame` 直接带 `width/height`。
4. **原始字符串里含 `)"`**：`R"("([^"]*)")"` 会被提前截断，需自定义分隔符 `R"re(...)re"`。
5. **合成测试素材要用精确原始帧构造**：ffmpeg `drawbox` 的表达式经 shell 转义后
   容易静默失效（画面全程静止），验证时须先逐帧算一遍差分确认素材真的有运动。

## 已知边界

- 系统 ffmpeg 不支持的编码会直接跳过该文件（状态里不产出事件）；生产日志建议再加一行提示。
- `stable_sec` 默认 0（不等文件写完），摄像头正在写共享目录时应改成 20。
- 自研 TOML/JSON 解析只覆盖本项目配置与事件格式，不是通用解析器。
- 生产模式把 ffmpeg 的 stderr 重定向到 `NUL`；设 `XC_DEBUG=1` 可看到完整命令行和诊断。
