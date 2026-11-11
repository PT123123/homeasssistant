"""binary_sensor：运动进行中（webhook 上报后保持 cooldown 秒再自动复位）。"""
from __future__ import annotations

from homeassistant.components.binary_sensor import (
    BinarySensorDeviceClass,
    BinarySensorEntity,
)
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant, callback
from homeassistant.helpers.device_registry import DeviceInfo
from homeassistant.helpers.dispatcher import async_dispatcher_connect
from homeassistant.helpers.entity_platform import AddEntitiesCallback
from homeassistant.helpers.event import async_call_later

from .const import (
    CONF_COOLDOWN,
    CONF_DEVICE,
    DEFAULT_COOLDOWN,
    DEFAULT_DEVICE,
    DOMAIN,
    SIGNAL_EVENT,
)


async def async_setup_entry(
    hass: HomeAssistant, entry: ConfigEntry, async_add_entities: AddEntitiesCallback
) -> None:
    holder = hass.data[DOMAIN][entry.entry_id]
    async_add_entities([MotionSensor(hass, entry, holder["config"], holder["store"])])


class MotionSensor(BinarySensorEntity):
    _attr_has_entity_name = True
    _attr_device_class = BinarySensorDeviceClass.MOTION

    def __init__(self, hass, entry: ConfigEntry, cfg: dict, store) -> None:
        self.hass = hass
        self._cfg = cfg
        self._store = store
        self._signal = f"{SIGNAL_EVENT}_{entry.entry_id}"
        self._attr_unique_id = f"{entry.entry_id}_motion"
        self._attr_name = "运动检测"
        self._attr_device_info = DeviceInfo(
            identifiers={(DOMAIN, entry.entry_id)},
            name=f"小米摄像头 · {cfg.get(CONF_DEVICE, DEFAULT_DEVICE)}",
        )

    async def async_added_to_hass(self) -> None:
        self.async_on_remove(
            async_dispatcher_connect(self.hass, self._signal, self._handle_event)
        )

    @callback
    def _handle_event(self) -> None:
        self.async_write_ha_state()
        if self._store.motion_active():
            self.async_on_remove(
                async_call_later(
                    self.hass,
                    self._cfg.get(CONF_COOLDOWN, DEFAULT_COOLDOWN),
                    self._expire,
                )
            )

    @callback
    def _expire(self, _now=None) -> None:
        self.async_write_ha_state()

    @property
    def is_on(self) -> bool:
        return self._store.motion_active()
