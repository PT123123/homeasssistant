"""xiaomi_camera 集成常量。由原 xiaomicamera 项目迁入。"""
from __future__ import annotations

DOMAIN = "xiaomi_camera"
DEFAULT_NAME = "小米摄像头"
VERSION = "0.8.0"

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

ATTR_START = "start"
ATTR_END = "end"
ATTR_SECONDS = "seconds"
ATTR_PEAK = "peak"
ATTR_REGION = "region"
ATTR_LABEL = "label"
