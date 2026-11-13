# ⚠️ 本目录已可废弃（2026-11-14）

本目录（xiaomicamera-cpp）的功能已由 Home Assistant 集成 **xiaomi_camera v0.9.0** 接管，
HA 现在是事件数据的唯一出口——查看、日报/周报、统计、给下游 AI 的契约全部在 HA 侧闭环。

## HA 侧对应能力

| 本目录功能 | 去处 |
|---|---|
| 事件接收 | HA webhook（`xiaomi_camera` 集成，事件落盘 `ha_config/xiaomi_camera_events/`，重启不丢） |
| 深色日报 | HA 服务 `xiaomi_camera.generate_report`（days=1）→ `/local/xiaomi_camera_report.html` |
| 周报 `--report-week` | 同一服务 days=7 → `/local/xiaomi_camera_week.html` |
| 24h 分布 / 区域统计 | HA「今日分析」视图（自定义卡片 `www/xiaomi-day-card.js`）+ 「今日时间线」传感器 attributes |
| 时序场景聚类 | HA 侧为「活跃段」聚类（拿不到画面指纹，摆放阶段识别仍需本目录或 App 端引擎） |
| Agent I/O bundle | `GET /api/xiaomi_camera/bundle?days=7`（schema 同名 `xc-agent-bundle/1.0` 对齐） |
| 控制台 UI | HA 仪表盘（首页 / 今日分析 / 历史周报 / PocketFleet / 设置向导） |

详见仓库根 `README-摄像头集成.md` 的「迁移覆盖」一节。

## 什么时候还需要本目录

只有当 PC 端还要**分析本地录像文件或 RTSP 长流**（ffmpeg 取帧 + 运动分析引擎）时才保留；
分析结果仍可用 `--ha-url + --ha-push` 直推 HA，与 v0.9.0 的落盘/报表完全兼容。

## 删除建议

确认不再做 PC 端录像分析后，可整目录删除（或与桌面旧 `xiaomicamera/` 一起移入回收站）。
删除前如需留底，可压缩归档到 `_archive/`。
