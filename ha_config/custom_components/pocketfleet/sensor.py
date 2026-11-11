"""sensor：当前任务 + 最近心跳时间（每台设备动态注册）。"""
from __future__ import annotations

import logging
import time

from homeassistant.components.sensor import SensorDeviceClass, SensorEntity
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant, callback
from homeassistant.helpers.device_registry import DeviceInfo
from homeassistant.helpers.dispatcher import async_dispatcher_connect
from homeassistant.helpers.entity_platform import AddEntitiesCallback

from .const import DOMAIN, SIGNAL_NODE, SIGNAL_NODE_ADDED

_LOGGER = logging.getLogger(__name__)


async def async_setup_entry(
    hass: HomeAssistant, entry: ConfigEntry, async_add_entities: AddEntitiesCallback
) -> None:
    holder = hass.data[DOMAIN][entry.entry_id]
    store = holder["store"]

    def device_info(device: str) -> DeviceInfo:
        return DeviceInfo(
            identifiers={(DOMAIN, store["devices"][device]["slug"])},
            name=f"PocketFleet {device}",
            manufacturer="PocketFleet",
            model="Android Worker",
        )

    @callback
    def add_new(device: str) -> None:
        async_add_entities(
            [
                TaskSensor(hass, entry, store, device, device_info(device)),
                LastSeenSensor(hass, entry, store, device, device_info(device)),
            ]
        )

    entry.async_on_unload(
        async_dispatcher_connect(hass, SIGNAL_NODE_ADDED, add_new)
    )
    for device in list(store["devices"].keys()):
        add_new(device)


class _Base(SensorEntity):
    _attr_should_poll = False

    def __init__(self, hass: HomeAssistant, entry: ConfigEntry, store: dict, device: str, device_info, key: str, name: str) -> None:
        record = store["devices"][device]
        self._store = store
        self._device = device
        self._key = key
        self._attr_unique_id = f"pocketfleet_{record['slug']}_{key}"
        self._attr_name = f"{device} {name}"
        self._attr_device_info = device_info
        self._unsub = None

    async def async_added_to_hass(self) -> None:
        self._unsub = async_dispatcher_connect(
            self.hass,
            SIGNAL_NODE.format(slug=self._store["devices"][self._device]["slug"]),
            self._on_update,
        )
        self.async_write_ha_state()

    async def async_will_remove_from_hass(self) -> None:
        if self._unsub:
            self._unsub()

    @callback
    def _on_update(self, _device: str, record: dict) -> None:
        self.async_write_ha_state()


class TaskSensor(_Base):
    def __init__(self, hass, entry, store, device, device_info) -> None:
        super().__init__(hass, entry, store, device, device_info, "task", "当前任务")

    @property
    def native_value(self) -> str:
        record = self._store["devices"].get(self._device) or {}
        if record.get("state") == "busy" and record.get("task"):
            return record["task"]
        return "空闲"


class LastSeenSensor(_Base):
    def __init__(self, hass, entry, store, device, device_info) -> None:
        super().__init__(hass, entry, store, device, device_info, "last_seen", "最近心跳")
        self._attr_device_class = SensorDeviceClass.TIMESTAMP

    @property
    def native_value(self):
        from datetime import datetime, timezone

        record = self._store["devices"].get(self._device) or {}
        seen = record.get("last_seen", 0)
        if not seen:
            return None
        return datetime.fromtimestamp(seen, tz=timezone.utc)
