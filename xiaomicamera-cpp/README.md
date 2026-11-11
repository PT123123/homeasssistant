# xiaomicamera-cpp — 电脑版的 C++ 实现（零第三方库、无 Python 运行时）

> **给 AI agent**：机器可读的结果与统一任务输入契约见 **[AGENT_IO.md](AGENT_IO.md)**
> （`out/agent/latest.json` 自包含 bundle / `--task task.json` / `GET /api/bundle` /
> `POST /api/task`，schema 带版本号）。人类继续看本文件与 HTML 报表。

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
结果是一个约 3.8 MB 的独立 exe（C++ 运行时已静态链接，见下文「Windows 性能」），
运行时只需要系统里能找到 `ffmpeg` / `ffprobe`。

## Windows 性能（2026-11-12 实测）

本机 12×60s 1080p25 H.264（testsrc2 合成、约 720s 总时长）文件夹扫描：

| 模式 | 墙钟 | 吞吐 | 说明 |
|---|---|---|---|
| `--jobs 1` | 7.9s | **92× 实时** | ffmpeg 单实例，解码本身已多线程（12×60s 1080p） |
| `--jobs 4` | 6.6s | **109× 实时** | 4 个 ffmpeg 并行 |
| `--jobs 12` | 6.3s | **115× 实时** | 与文件数相同；本机 CPU 富余时收益趋缓，NAS/慢盘收益更大 |
| `--jobs 12 --fast-scan` | 0.8s | **795× 实时** | 只解 I 帧 + 并行；事件边界 ±1 个 GOP，适合整盘回扫 |

（22 核本机实测；`--jobs 0` 自动 = 核数一半、上限 8。）

- **并行**（`--jobs N` / `[folder] jobs`）：文件级 worker 池，每个 worker 独立 ffmpeg 子进程
  + 独立分析器；EventStore 内部有锁，落盘/去重安全。并行结果与串行逐字节一致（已验证）。
  每个文件打印 `wall/video/倍速`，结尾汇总总吞吐。
- **快扫**（`--fast-scan` / `[folder] fast_scan`）：ffmpeg 输入级 `-skip_frame nokey`，
  只解 I 帧。时间轴仍准（fps 滤镜按 PTS 输出），但画面内容只在关键帧采样——
  小米录像 GOP 通常 1~2s，误差可接受；基准素材 GOP 10s 时事件会漏检，属预期。
  适合「整盘回扫建索引」，重要文件再用普通模式精扫。
- **HA 上报异步化**：每个事件的网络 POST 放独立线程（cfg/payload 按值拷贝），
  实时流与并行扫描都不再被网络卡住读帧；退出前 drain 全部完成。
- **静态链接**：`-static -static-libgcc -static-libstdc++`，exe 不再依赖
  `libstdc++-6.dll` 等运行时 DLL。此前动态链接版在 PATH 上有旧版 GCC 运行时的机器
  （如装了 Git/Strawberry Perl）会 `STATUS_ENTRYPOINT_NOT_FOUND` 秒退（exit 127 无输出），
  静态链接后任意 Windows 双击即用。
- 分析器 ROI 掩码按帧尺寸缓存一次（此前每像素做两次除法 + rect 遍历）；
  管道读帧缓冲加大到 1 MB，减少系统调用往返。

## 场景聚类：自动识别「摄像头摆放阶段」（2026-11-12 新增）

摄像头大多时间静止，位置几年一换、中途可能只调视角。本模块把历史录像自动归成
**时序场景段**（场景 A → 场景 B → …），回答「这个摄像头一共有过几种摆法、各用了多久」：

```
录像 ──(每 10s 窗口压成 8x8 灰度指纹)──> 与当前场景算零均值相关（皮尔逊，抗昼夜/曝光）
        │  >= match_corr → 同一场景（代表指纹缓动吸收季节缓变）
        │  连续 2 窗不匹配 → 确认换场景；新段起点回溯到第一个不匹配窗口（不留空档）
        └─ 全部分段按时间排序做链式重建：只与当前场景比、永不回头（A 跳 B 后不会并回 A），
           < flicker_sec 的过渡/遮挡段自动并入前段；场景编号按时间顺序 A/B/C…AA…
```

- **与处理顺序无关**：分段先落盘 `data/scenes/segments.jsonl`，重建是纯函数——
  乱序并行分析的文件、重跑的文件都能收敛到同一份时间线。
- **产物**：`reports/scenes.html`（场景一览 + 每场景 8×8 指纹马赛克 + 切换点）；
  日报/回看索引/周报的事件表多一列「场景」；控制台 `GET /api/scenes`。
- **开关与参数**：`[scene] enabled/window_sec/match_corr/flicker_sec/flush_sec/ema_alpha`
  （config.toml 有注释）。`match_corr` 降到 0.7 会拆得更细（视角微调也算新场景）。
- **已知边界**：纯平画面（无结构）相关性恒为 0，会被当成不同场景；一天内的昼夜
  切换靠归一化抑制，极端红外夜景若被误拆，把 `match_corr` 略降即可；场景边界精度
  ± 一个窗口（10s）。

## 场景聚类实现要点（踩坑）

- 相关性用「各自零均值再求皮尔逊」等价于 NCC，照明整体变亮/变暗不改变相关值；
  但纯平块（方差≈0）无结构信息，直接判 0。
- `SceneWatcher` 换场景需连续 2 窗 miss（抗单窗噪声），同时记录第一个 miss 窗的
  起点用于回溯，保证 A/B 段之间无时间空档。
- 实时模式每 flush_sec（默认 30 分钟）落地一段续段，重建阶段相邻同场景段按相关性
  自动合并，因此实时与存量两条路径共享同一份数据模型。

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
$EXE --selftest                 # 39 项纯逻辑断言，不需要 ffmpeg
$EXE --folder-once --dir ... --dry-run    # 只列候选文件
$EXE --folder-once --dir ... --force      # 重跑已处理文件（先撤旧事件，不重复）
$EXE --folder-once --dir ... --jobs 8     # 手动指定并行 worker 数（默认自动=核数一半，上限 8）
$EXE --folder-once --dir ... --fast-scan  # 只解关键帧：粗扫快 5~6 倍，事件边界 ±1 个 GOP

# 5) 直推 Home Assistant（内置 WinHTTP，无需 Python / ha_bridge.py）
$EXE --source x.mp4 --out out --ha-url "http://<HA>:8123/api/webhook/<ID>" --ha-device livingroom --ha-push
$EXE --source x.mp4 --out out --ha-url "..." --ha-dry-run   # 只打印 payload，不发送

# 6) 周报 + 事件片段抽取（ffmpeg 流拷贝，失败自动转重编码）
$EXE --out out --report-week 7        # 生成 reports/week_7.html（可独立运行）
$EXE --out out --extract-clips        # 把每个带源文件的事件切成 clips/<日期>_<时间>.mp4（可独立运行）
$EXE --out out --report-scenes        # 独立重建场景时间线 -> reports/scenes.html（可独立运行）
```

常用覆盖参数：`--config`、`--fps`、`--width`、`--ffmpeg <path>`、`--out`、
`--preset fast|balanced|fine`。控制台模式加 `XC_NO_BROWSER=1` 可跳过自动开浏览器
（开机自启 / 无头场景用）。

## 分析档位：性能 ↔ 信息量的三档权衡（2026-11-12）

| 档位 | 取帧 | 分析宽度 | 场景窗口 | 适合 | 22 核实测（12×60s 1080p） |
|---|---|---|---|---|---|
| **fast 极速** | 关键帧快扫 + 1fps | 160px | 20s | 整盘粗扫、建索引 | **622× 实时**（720s 素材 1.0s） |
| **balanced 均衡** | 1fps（config 值） | 160px | 10s | 日常默认 | 119× 实时 |
| **fine 精细** | 2fps | 320px | 5s / 阈值 0.78 / 质心加倍 | 边界最细、信息最全 | 114× 实时，**采样密度 ×2** |

- CLI `--preset <p>` > config.toml `[preset] name` > 默认 balanced；`--fps/--width/--fast-scan`
  显式给过的值永远优先于档位。
- 控制台「摄像头」页两处档位选择器（实时 / 存量），按任务即时生效，不改全局配置。
- 本机实测 fine 只比 balanced 慢 ~5%（瓶颈在 ffmpeg 全帧解码），**几乎免费换来双倍
  采样密度**；fast 跳过非关键帧解码所以快 6 倍，但事件/场景边界 ±1 个 GOP。
- fine 档的事件质心轨迹点加倍（`[motion] centroid_every=2`）；三档共用同一套
  事件 JSONL / 场景分段 / 报表产物，档位只影响精度与速度，不改变数据格式。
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

- `cmake --build` 一次通过；`--selftest` **68/68 通过**（时间解析、JSON、3×3 区域、
  事件状态机、亮度抑制、全局运动抑制、落盘/撤旧/日报/去重、HA payload 字段、
  URL 解析、命令守卫、clamp_jobs、ROI 掩码两路、场景聚类五组、档位归一化与
  显式覆盖优先级、agent 任务校验五路、agent bundle 结构自包含）。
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
- 2026-11-12 性能与并行：jobs=1 与 jobs=4 对 4×60s 1080p 素材输出**逐字节一致**；
  去重/`--force` 撤旧在并行下正常；控制台 `POST /api/analyze/folder` 并行跑通
  （自动 jobs=4，任务日志与报表齐全）；fast-scan 同素材 568× 实时（见上表）；
  PowerShell 与 Git Bash 双环境运行正常（静态链接后无 DLL 依赖）。
- 2026-11-12 场景聚类端到端：合成「彩条 40s → RGB 测试图 40s」单文件分析，
  两段切换点精确落在 40s、无空档，指纹结构差异明显；4 文件（2 摆放 × 2 文件）
  乱序并行 `--folder-once` 后重建为 **2 个场景 / 4 个分段**，与处理顺序无关；
  日报/回看索引事件行正确标注场景字母；控制台 `GET /api/scenes` 返回时间线。
- 2026-11-12 对抗测试（更难）：同场景昼夜亮度版与 16px 平移版**正确并入同一场景**；
  三摆放跨月 6 文件乱序并行 → 3 场景；15s 黑屏遮挡不拆假场景；`--force` 重跑
  无重复分段。期间抓出并修复 `build_scenes` 悬垂指针（members 裸指针 → 下标 +
  SceneTimeline，曾导致 --report-scenes 偶发 abort 0xC0000409）。
- 2026-11-12 档位三档端到端：fast 622×（关键帧快扫）· balanced 119× ·
  fine 114× 但同事件 samples 58→117（采样密度翻倍）；控制台翻新（档位选择器 +
  摆放阶段时间线 Tab）浏览器截图验收通过。
- 2026-11-12 Agent I/O（AGENT_IO.md）：`--task` 全链路（analyze_folder 12 文件 →
  result JSON `files_processed:12` + bundle `total_events:12` + 场景）；
  HTTP `POST /api/task` 异步任务 + `GET /api/task-result?id=` 轮询 + 校验失败
  中文报错；`GET /api/bundle` 直读。期间修掉两个底层雷：
  ① `json_stringify` 对程序构造的 Num 一律输出 0（解析器存原始字面量在 str、
  构造值只填 num，stringify 却只看 str——控制台 API 的构造数值字段一直被吞）；
  ② `file_size` 短暂锁（杀软扫盘/NAS 瞬断）导致候选间歇全灭，加 3×120ms 重试；
  ③ `/api/task` 前缀撞车吞掉 `/api/task-result`，注册顺序已修。

## 实现中踩到并修掉的坑

0. **MinGW 动态链接 + PATH 旧运行时 DLL = exe 秒退（exit 127、零输出）**：
   Strawberry g++ 13.2 编出的 exe 找 `libstdc++-6.dll` 时，PATH 上更靠前的
   `Git\mingw64\bin` 里那份旧版先被加载 → `STATUS_ENTRYPOINT_NOT_FOUND` (0xC0000139)。
   修复：`-static -static-libgcc -static-libstdc++` 静态链接（CMakeLists 已配），
   顺带把 exe 变成真正的单文件。诊断手法：PowerShell 直接调用拿
   `$LASTEXITCODE`（-1073741511）比 bash 的 127 有信息量得多。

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
