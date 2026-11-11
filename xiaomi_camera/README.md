# xiaomi_camera — Home Assistant 自定义集成

原 `xiaomicamera` 项目的 **HA 层**。整个项目现在分成三层，互不夹带：

| 层 | 目录 | 说明 |
|---|---|---|
| 电脑版（C++，主实现） | `../xiaomicamera-cpp/` | Windows 本地 C++17 单 exe，ffmpeg 取帧 + 纯 C++ 分析，**内置 WinHTTP 直推 HA**，无需 Python 运行时 |
| 电脑版（Python，已归档） | `_archive/xiaomicamera-pc-20261111/` | 原 Python/OpenCV 全功能管线，已归档，按需取回 |
| 手机 App | `../mi-home-control/` | 安卓上登录、取流、机内分析与日报 |
| **HA 集成（本目录）** | `xiaomi_camera/` | 接收 webhook 事件、暴露实体、触发自动化、生成 HA 侧日报 |

本集成只认归一化后的 `motion_event` payload，**不知道事件来自手机还是电脑**：
- 手机 App 用 Java `EventReporter` 直接 POST；
- 电脑版（C++）在 `xiaomicamera-cpp.exe` 里**内置 WinHTTP 直推**，分析结束即把事件归一化成
  `motion_event` POST（默认关闭，加 `--ha-url` + `--ha-push` 开启）。**原 `ha_bridge.py` 已随
  Python 版归档，不再是电脑端推荐的上报方式**——C++ 的 payload 字段与下方 webhook 完全对齐，无需桥接进程。

集成**不需要**访问小米云，也**不需要** HA 服务端能直连摄像头；唯一必需的网络访问是
上报端 → HA webhook，以及可选地由 HA 主动向 go2rtc 拉一张快照。

## 安装

把 `custom_components/xiaomi_camera/` 整个目录拷到 HA 配置目录的
`config/custom_components/xiaomi_camera/`，重启 Home Assistant，
然后在「设置 → 设备与服务 → 添加集成」搜索 **小米摄像头分析**（也可通过 HACS 添加自定义仓库）。

| 配置项 | 说明 | 默认值 |
|---|---|---|
| go2rtc API 地址 | 手机 App 内置服务是 `http://<手机IP>:12984`；电脑版/Termux 是 `:1984` | `http://127.0.0.1:1984` |
| RTSP 流地址 | 供 HA stream 做实时播放，留空则只有快照 | `rtsp://127.0.0.1:8554/livingroom` |
| 流名称 | go2rtc 里注册的 stream 名 | `livingroom` |
| 设备标识 | 用于事件去重与日报标题 | `livingroom` |
| 运动状态保持秒数 | webhook 之后 `binary_sensor` 保持 `on` 的时长 | `30` |

> 手机 App 的 go2rtc 默认只绑 `127.0.0.1`，HA 若跑在另一台机器上，
> 需要让 go2rtc 监听局域网地址，或改用电脑版；否则只有 webhook 上报可用，
> camera 实体会取不到快照（不影响运动事件与日报）。

## 接入上报端

配置完成后，集成会注册一个 webhook，地址形如
`http://<HA地址>:8123/api/webhook/<随机ID>`（随机 ID 存在 config entry 的
`webhook_id` 字段，启动日志也会打印）。两端可任选、也可同时接：

**手机 App**：米家控制台 →「摄像头」Tab → 底部「上报到 Home Assistant」填入完整地址并保存。
留空则完全不上报，只在手机本地记录。

**电脑版（C++，主实现，不依赖 App）**：

```bash
cd ../xiaomicamera-cpp
./build/xiaomicamera-cpp.exe --source x.mp4 --out out \
    --ha-url "http://<HA>:8123/api/webhook/<ID>" --ha-device livingroom --ha-push
# 只看会推几条（打印 payload，不发送）：
./build/xiaomicamera-cpp.exe --source x.mp4 --out out --ha-url "..." --ha-dry-run
```

C++ 在每次事件闭合时直接把 `duration_sec / peak_motion / zone / labels` 归一成下面的格式，
通过系统 `winhttp.dll` 增量 POST，失败只写本地日志、可重试；`--ha-push` 缺省为关闭。
（原 Python `ha_bridge.py` 已归档在 `_archive/xiaomicamera-pc-20261111/`，无需再装 Python 环境。）

**统一 payload**：

```json
{
  "type": "motion_event",
  "device": "livingroom",
  "event": {
    "start": "16:42:03", "end": "16:42:19",
    "seconds": 16, "peak": 0.0312,
    "region": "中左", "label": "motion"
  }
}
```

无效或重复的 payload 会被忽略（按 device + start + end 去重）；上报失败只写各自日志，
不影响本机采集与分析。

## 提供的实体与事件

| 实体 | 内容 |
|---|---|
| `camera.*_实时画面` | 从 `/api/frame.jpeg` 拉缩放 JPEG；配了 RTSP 时支持流播放 |
| `binary_sensor.*_运动检测` | 上报后 `on`，cooldown 秒后自动 `off` |
| `sensor.*_今日事件` / `今日峰值` / `最近一次事件` / `已处理帧` | 统计与最近事件属性 |

- 每次有效上报触发 `xiaomi_camera_motion` 事件，带 `device/start/end/seconds/peak/region`，
  可直接联动 `hass-xiaomi-miot/blueprints/automation/camera-recording-notify*.yaml`。
- 服务 `xiaomi_camera.generate_report` 生成深色 HTML 日报到
  `www/xiaomi_camera_report.html`，浏览器访问 `/local/xiaomi_camera_report.html`。

## 目录

```
custom_components/xiaomi_camera/
├── __init__.py / config_flow.py / const.py     集成骨架与 webhook
├── event_store.py                             纯 Python 事件存储与日报（可离线测试）
├── camera.py / binary_sensor.py / sensor.py   HA 实体
└── manifest.json / services.yaml / strings.json / translations/
tests/                                          不依赖 HA 服务端的单元测试
```

集成**不含**电脑版分析管线（C++ 主实现在 `../xiaomicamera-cpp/`，原 Python 版已归档在
`_archive/xiaomicamera-pc-20261111/`），所以 HA 环境不需要装 numpy / opencv / onnxruntime，零额外依赖。

## 验证（不需要 HA 服务端）

```bash
cd xiaomi_camera
python -m unittest discover -s tests -v
python -m compileall -q custom_components/xiaomi_camera
```
