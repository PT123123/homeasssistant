"""camera 实体：从 go2rtc 服务端拉缩放后的单帧 JPEG，并把 RTSP 交给 HA stream。"""
from __future__ import annotations

import logging

from aiohttp import ClientTimeout
from homeassistant.components.camera import Camera, CameraEntityFeature
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant
from homeassistant.helpers.aiohttp_client import async_get_clientsession
from homeassistant.helpers.device_registry import DeviceInfo
from homeassistant.helpers.entity_platform import AddEntitiesCallback

from .const import (
    CONF_DEVICE,
    CONF_GO2RTC_URL,
    CONF_RTSP_URL,
    CONF_STREAM,
    DEFAULT_DEVICE,
    DEFAULT_GO2RTC_URL,
    DEFAULT_STREAM,
    DOMAIN,
    VERSION,
)

_LOGGER = logging.getLogger(__name__)


async def async_setup_entry(
    hass: HomeAssistant, entry: ConfigEntry, async_add_entities: AddEntitiesCallback
) -> None:
    cfg = hass.data[DOMAIN][entry.entry_id]["config"]
    async_add_entities([Go2rtcCamera(entry, cfg)])


class Go2rtcCamera(Camera):
    _attr_has_entity_name = True

    def __init__(self, entry: ConfigEntry, cfg: dict) -> None:
        super().__init__()
        self._cfg = cfg
        self._attr_unique_id = f"{entry.entry_id}_camera"
        self._attr_name = "实时画面"
        self._attr_device_info = DeviceInfo(
            identifiers={(DOMAIN, entry.entry_id)},
            name=f"小米摄像头 · {cfg.get(CONF_DEVICE, DEFAULT_DEVICE)}",
            manufacturer="Xiaomi",
            model="xiaomi_camera / go2rtc",
            sw_version=VERSION,
            configuration_url=cfg.get(CONF_GO2RTC_URL, DEFAULT_GO2RTC_URL),
        )
        if cfg.get(CONF_RTSP_URL):
            self._attr_supported_features = CameraEntityFeature.STREAM

    @property
    def stream_source(self) -> str | None:
        return self._cfg.get(CONF_RTSP_URL) or None

    async def async_camera_image(
        self, width: int | None = None, height: int | None = None
    ) -> bytes | None:
        base = str(self._cfg.get(CONF_GO2RTC_URL, DEFAULT_GO2RTC_URL)).rstrip("/")
        stream = self._cfg.get(CONF_STREAM, DEFAULT_STREAM)
        url = f"{base}/api/frame.jpeg?src={stream}&w={width or 640}&h={height or 360}"
        session = async_get_clientsession(self.hass)
        try:
            async with session.get(url, timeout=ClientTimeout(total=8)) as resp:
                if resp.status == 200:
                    return await resp.read()
                _LOGGER.debug("取帧返回 %s", resp.status)
        except Exception as err:  # 手机离线时不应刷屏报错
            _LOGGER.debug("取帧失败: %s", err)
        return None
