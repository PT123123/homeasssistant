"""xiaomi_camera 集成常量。由原 xiaomicamera 项目迁入。"""
from __future__ import annotations

DOMAIN = "xiaomi_camera"
DEFAULT_NAME = "小米摄像头"
VERSION = "0.9.0"

CONF_GO2RTC_URL = "go2rtc_url"
CONF_RTSP_URL = "rtsp_url"
CONF_STREAM = "stream"
CONF_DEVICE = "device"
CONF_WEBHOOK_ID = "webhook_id"
CONF_COOLDOWN = "cooldown"

DEFAULT_GO2RTC_URL = "http://127.0.0.1:1984"
DEFAULT_RTSP_URL = "rtsp://127.0.0.1:8554/livingroom"
DEFAULT_STREAM = "livingroom"
DEFAULT_DEVICE = "livingroom"
DEFAULT_COOLDOWN = 30

PLATFORMS = ["camera", "binary_sensor", "sensor"]

SIGNAL_EVENT = "xiaomi_camera_event"
EVENT_MOTION = "xiaomi_camera_motion"
SERVICE_GENERATE_REPORT = "generate_report"
REPORT_FILENAME = "xiaomi_camera_report.html"
WEEK_FILENAME = "xiaomi_camera_week.html"
EVENT_REPORT_GENERATED = "xiaomi_camera_report_generated"

ATTR_START = "start"
ATTR_END = "end"
ATTR_SECONDS = "seconds"
ATTR_PEAK = "peak"
ATTR_REGION = "region"
ATTR_LABEL = "label"
ATTR_DAYS = "days"

# 事件历史落盘目录（HA config 下），重启不丢；周报/Agent bundle 从这里回读
EVENTS_DIRNAME = "xiaomi_camera_events"
HISTORY_DAYS = 7
# 间隔超过该秒数的事件归为新「活跃段」（cpp 时序聚类的 HA 等价物）
SESSION_GAP_SEC = 1500
BUNDLE_URL = "/api/xiaomi_camera/bundle"
