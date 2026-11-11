"""binary_sensor：每台 PocketFleet 设备一个在线传感器（动态注册）。"""
from __future__ import annotations

import logging

from homeassistant.components.binary_sensor import (
    BinarySensorDeviceClass,
    BinarySensorEntity,
)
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
        async_add_entities([NodeOnlineSensor(hass, entry, store, device, device_info(device))])

    entry.async_on_unload(
        async_dispatcher_connect(hass, SIGNAL_NODE_ADDED, add_new)
    )
    # HA 重启后恢复已知名设备
    for device in list(store["devices"].keys()):
        add_new(device)


class NodeOnlineSensor(BinarySensorEntity):
    _attr_should_poll = False

    def __init__(self, hass: HomeAssistant, entry: ConfigEntry, store: dict, device: str, device_info) -> None:
        record = store["devices"][device]
        self._store = store
        self._device = device
        self._attr_unique_id = f"pocketfleet_{record['slug']}_online"
        self._attr_name = f"{device} 在线"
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

    @property
    def is_on(self) -> bool:
        record = self._store["devices"].get(self._device)
        return bool(record and record["state"] in ("online", "busy"))

    @property
    def extra_state_attributes(self) -> dict:
        record = self._store["devices"].get(self._device) or {}
        return {
            "node_state": record.get("state", "unknown"),
            "task": record.get("task", ""),
            "last_seen": record.get("last_seen", 0),
        }
