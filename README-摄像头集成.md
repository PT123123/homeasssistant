# 小米摄像头功能并入说明（2026-11-11）

原桌面项目 `xiaomicamera/` 的功能已全部迁入本目录，按**三层**落地：电脑版独立成夹，
手机 App 与 HA 集成各自独立，彼此不共享凭据、不共享端口。旧目录由用户手动作废。

其中**电脑版现在以 C++ 实现为主**：零第三方库、无 Python 运行时的 `xiaomicamera-cpp/`
（编译成一个 ~630 KB 的 exe，自带 WinHTTP 直推 HA）。原来的 Python/OpenCV 全功能管线
`xiaomicamera-pc/` 已归档到 `_archive/xiaomicamera-pc-20261111/`（压缩备份
`_archive/xiaomicamera-pc-backup-20261111.tar.gz`），不再参与日常构建，需要光流/ORB/ONNX
精细复盘时可从归档取回；两者事件格式兼容。

## 三层结构

| 层 | 位置 | 跑在哪 | 职责 |
|---|---|---|---|
| **电脑版（Python，已归档）** | `_archive/xiaomicamera-pc-20261111/` | Windows PC | 原 Python/OpenCV 全功能管线（光流 / ORB / ONNX / 周报），已从主树移出，按需取回；日常不再维护 |
| **电脑版（C++，主实现）** | `xiaomicamera-cpp/` | Windows PC | C++17 单 exe：ffmpeg 子进程吐 raw 灰度帧 → 纯 C++ 帧差 + 事件状态机 → 事件 JSONL / 日报 / 回看索引；**内置 WinHTTP 直推 HA**；零第三方库、无需 Python 运行时；与 Python 版事件格式兼容 |
| **手机 App** | `mi-home-control/`（v0.9.0） | 安卓手机 | 本机登录小米账号、内置 go2rtc 实时取流与机内分析；**另可从系统文件选择器选存量录像离线分析**；前台服务保活、开机自启 |
| **HA 集成** | `xiaomi_camera/`（0.8.0） | HA 服务端 | 接收 webhook 事件 → camera / binary_sensor / sensor 实体、自动化事件、HA 侧日报 |

关键区分：**手机版与电脑版各自有独立的 HA 上报实现**——
- 手机 App：Java `EventReporter`，直接 POST `seconds/peak/region` 格式；
- 电脑版（C++）：`xiaomicamera-cpp.exe` **内置 WinHTTP 直推**，分析结束即把事件归一化成
  `motion_event` 增量 POST（默认关闭，加 `--ha-url` + `--ha-push` 开启，`--ha-dry-run` 只打印）。
  **原 Python `ha_bridge.py` 已随 `xiaomicamera-pc/` 归档，不再是电脑端的推荐上报方式**——
  C++ 的 payload 字段（`start/end` 用 `fmt_hms`、`seconds` 取整、`peak` 4 位、`region` 取 `zone()`、
  `label:"motion"`）与 `xiaomi_camera` 的 webhook 完全对齐，无需任何桥接进程。

HA 集成只认统一后的 `motion_event`，不知道事件来自哪一端；两端可任选、也可同时接
（按 device + start + end 去重）。三层都可独立使用，没有 HA 服务端也照样出日报。

## 实时 vs 存量（两端都能跑，实现不同）

| | 实时 | 存量录像 |
|---|---|---|
| 电脑版 Python（已归档） | `run.py` + go2rtc RTSP，OpenCV 全管线（光流 / ORB / ONNX） | `run.py --folder-once` / `--folder-watch` / `--source x.mp4`，`folderwatch.py` 只读 NAS 共享目录，`processed.json` 去重、`index_<日期>.md` 回看索引 |
| 电脑版 C++ | `xiaomicamera-cpp.exe --source rtsp://...`，ffmpeg 管道取帧，断流自动重连 | 同一个 exe 的 `--source x.mp4` / `--folder-once` / `--folder-watch`，`processed.json` 去重 + 重跑撤旧、`index_<日期>.md` 回看索引 |
| 手机 App | `CameraService` + `Analyzer`：2fps 拉 go2rtc 缩放 JPEG | `ClipService` + `ClipAnalyzer`：SAF 选文件/目录，`MediaMetadataRetriever` 按 1fps 抽帧，`processed_clips.json` 去重、`index_<日期>.md` 回看索引 |
| 凭据 | 手机实时需要小米账号；电脑版实时需要 go2rtc token | **两端都不需要任何账号或网络**，纯读本地/共享录像 |

手机端存量是 v0.9.0 新增，与实时共用同一份 `events_<日期>.json` 和同一套日报 HTML 模板，
所以同一天的实时事件与存量事件会自然合并；实时路径（`Analyzer` / `CameraService`）一行未改。
历史录像事件默认不推送 HA（HA 是实时联动）；但 C++ 版跑完 `--source` / `--folder-once` 后
可加 `--ha-push`（配合 `--ha-url`）把存量事件一并补推，无需 `ha_bridge.py`。

## 迁移映射

| 原 xiaomicamera | 新位置 | 说明 |
|---|---|---|
| `android/.../dev/xiaomicamera/app/*.java` | `mi-home-control/app/src/main/java/com/mihome/console/camera/` | 五个类原样移植，改包名/端口/action 前缀；新增 `EventReporter.java`、`ClipAnalyzer.java`、`ClipService.java` |
| `android/.../libgo2rtc.so`、`assets/login.html` | `mi-home-control/app/src/main/` 对应目录 | `useLegacyPackaging=true`，Android 直接 exec；WebView 同源登录 |
| `android/.../MainActivity.java` | `mi-home-control/.../PageCamera.kt` | 改成第五 Tab，复用 Theme 控件工厂；v0.9.0 增加「存量录像」卡片与 SAF 回调 |
| `connect.py` / `pipeline.py` / `detectors.py` / `features.py` / `checks.py` / `report.py` / `run.py` / `folderwatch.py` / `probe.py` / `logtee.py` | **`_archive/xiaomicamera-pc-20261111/`** | 电脑版主体，3459 行原样迁入、已归档，按需取回 |
| `config.toml` / `requirements.txt` / `go2rtc.yaml.example` / `tools/go2rtc.exe` / `models/` / `bench/` / `reports/` / `selftest*.py` / `tests/` | **`_archive/xiaomicamera-pc-20261111/`** | 电脑版配置、Windows 二进制、权重、基准、历史日报与 28 项单测，已归档 |
| `README.md`、算法与部署文档 | `_archive/xiaomicamera-pc-20261111/docs/` | 电脑版文档，已归档 |
| `ha_bridge.py`（已归档） | `_archive/xiaomicamera-pc-20261111/ha_bridge.py` | 曾是电脑版 → HA 的可选桥接（8 项离线单测）；现 C++ 已内置 WinHTTP 直推，桥接不再需要 |
| 电脑版 C++ 重写（主实现） | **`xiaomicamera-cpp/`** | CMake + C++17 单 exe（~3.9 MB，C++ 运行时静态链接、无 DLL 依赖），ffmpeg 取帧 + 纯 C++ 分析；事件格式与 Python 版兼容；**68 项内置自检**；内置 HA 直推（异步）/ 周报 / 片段抽取；**三档分析档位（fast 622× / balanced 119× / fine 信息量×2）**；存量目录**多文件并行扫描（--jobs）+ 关键帧快扫**；**时序场景聚类（识别摄像头摆放阶段，reports/scenes.html + 控制台时间线 Tab）**；**Agent I/O 契约（AGENT_IO.md：`out/agent/latest.json` 自包含 bundle + `--task` 任务规格 + `/api/bundle` `/api/task` HTTP 接口）**；无需 Python 运行时 |
| `phone_bundle/`（Termux 部署）、`android/` 构建产物、`data/`、`phone_screen*.png` | `_archive/xiaomicamera-full-backup-20261111/` | 完整备份 740 文件 / 489 MB；手机版源码另已并入 App |

## 端口与凭据边界

| 服务 | API | RTSP | 备注 |
|---|---|---|---|
| 电脑版 / Termux | 1984 | 8554 | 本机或局域网 |
| 电脑版 C++ | — | — | 自身不监听端口，只作为 RTSP 客户端拉流；数据写在 `--out` 目录 |
| 米家控制台 App（实时） | 12984 | 19554 | 只绑 127.0.0.1 |
| 米家控制台 App（存量分析） | — | — | 不监听任何端口，只读用户选中的文件 |
| 旧独立 APK `dev.xiaomicamera.app` | 11984 | 18554 | 可并存，同账号可能互踢 |

- 电脑版 token 在归档的 `xiaomicamera-pc/tools/go2rtc.yaml`（`.gitignore` 已排除，不要外传）。
- 手机 App 的 go2rtc token 在私有目录 yaml + AndroidKeyStore；「我的」页米家云
  serviceToken 是另一套凭据，三者互不干扰。
- 存量录像分析不产生也不使用任何凭据，只持有用户通过系统文件选择器授予的临时读权限。
- C++ 版不接触小米账号、不写入任何 token，只读本地/共享录像或现成的 RTSP 地址。
- 同一小米账号不建议多端同时常驻。

## 验证记录

- `mi-home-control`：`gradlew assembleDebug --offline` 一次过；签名 v2、
  versionCode 11 / 0.9.0；内置 ELF 在红米上直接 exec 打印
  `go2rtc version 1.9.15 (7c05066) linux/arm64`；已安装 `com.mihome.console`。
  v0.9.0 的存量分析为纯 Java/SDK 实现，编译通过；时间还原规则对
  `20261110_103000.mp4`、`2026-11-10/10/clip.mp4` 等命名做过等价正则验证。
- `xiaomicamera-pc`（已归档）：`python -m unittest discover -s tests -q` → **38 项全过**
  （原 28 项核心 + 8 项 HA 桥接 + 附带）；`compileall` 通过。归档前状态，现位于 `_archive/xiaomicamera-pc-20261111/`。
- `xiaomicamera-cpp`：`cmake --build`（MinGW g++ 13.2）一次过，`--selftest` **34/34**；
  合成录像单文件 / 文件夹两条路径都出 1 个事件（5.5s / 10 帧），二次运行去重生效、
  `--force` 撤旧生效；日报 HTML、回看索引、processed.json 内容校验通过；
  事件必需字段与 Python 版 baseline 逐字段比对零缺失；真实录像验证 `--report-week` / `--extract-clips`
  独立运行成功、`--ha-url` + `--ha-push` 走 WinHTTP 直推 HA；本机 go2rtc 上验证 RTSP 取帧命令
  可读帧（真实摄像头长流压测未做）。详见 `xiaomicamera-cpp/README.md`。
- `xiaomi_camera`：`python -m unittest discover -s tests -q` → **13 项全过**；
  不依赖 HA 服务端，零额外 pip 依赖。
- 原 `xiaomicamera`：28 项单测回归通过（旧目录处理前执行）。

## 旧目录作废状态

1. 已完成：`_archive/xiaomicamera-full-backup-20261111/` 完整备份（740 文件 / 489 MB，
   文件数与源一致）；`_archive/xiaomicamera-file-list-20261111.txt` 740 行完整清单。
2. 已完成：加粗危险警告、逐项风险说明、用户二次确认。
3. **未能由我执行**：两种 Windows 回收站实现都被本机安全策略拦下
   （`Add-Type` 禁止运行时编译 .NET、`Shell.Application` 禁止 COM 实例化）。
   按约定没有换 shell 绕过，`xiaomicamera/` 原目录**完全未动**。
4. 用户决定：**自己在资源管理器里按 Delete**，把目录送进回收站。
   注意 `.workbuddy/` 是项目元数据，建议删除前先拖出保留。

## 本机 Home Assistant（WSL2，2026-11-12 搭建）

**部署形态**：WSL2 Ubuntu-24.04 内 HA Core 2026.2.3（venv `/root/ha-venv`），
配置目录在本仓库 `ha_config/`（Windows 侧，拷到别的机器即可迁移）。

- **已装集成**：`custom_components/` 下三个——
  ① `xiaomi_camera`（本项目，已配置 entry「小米摄像头 · livingroom」，webhook 已通）；
  ② `xiaomi_home`（小米官方米家集成）；③ `xiaomi_miot`（社区）。
  后两个需在 HA 界面（设置 → 添加集成）登录小米账号后设备才进来。
- **闭环已验证**：xiaomicamera-cpp `--ha-push` → webhook → 事件入库 →
  binary_sensor「运动检测」+ sensor「今日事件/峰值/最近一次事件」全部联动。
- **访问**：http://127.0.0.1:8123 ；账号 mihome，密码与 token 见
  `ha_config/.local_secret`（已被 .gitignore 排除，勿外传）；
  webhook 地址存 `ha_config/.local_secret.webhook`。
- **启动**：手动跑 `start_ha.bat`（工作区根）；要开机自启就把这个 bat
  拖进「shell:startup」文件夹（本会话沙箱拦了写入，需手动放一次）。
- **面板**：`ha_config/ui-lovelace.yaml`（YAML 模式）+ `themes/mihome_dark.yaml`
  深色主题（用户 → 主题里选）。
- **迁移到其它机器**：装 WSL2 + python3.13 venv（或直接 HAOS），把 `ha_config/`
  拷过去 `hass -c <路径>` 即可；sqlite 记录库在 WSL 内 `/root/ha.db`，
  摄像头事件内存态重启清零。

## APK v0.10.0（versionCode 12）

- **快捷指令**：首页新增「快捷指令」区（组合动作卡片，点击顺序执行、长按编辑）；
  编辑器支持从可控实体添加 开/关/26°/运行/按下/启动 等动作序列；
  内置 回家/离家/晚安/起床 四个模板按现有设备自动填充；
  可注册成**动态桌面快捷方式**（长按应用图标可见，直接一键执行）。
  数据存本机 prefs，随 Store 其它配置一起走。
- 构建与验证：`gradlew assembleDebug --offline` 通过、`testDebugUnitTest` 通过、
  已 `lanpub add` 入仓库（`com.mihome.console_12.apk`），同步副本到根目录
  `MiHomeControl-debug.apk`。
