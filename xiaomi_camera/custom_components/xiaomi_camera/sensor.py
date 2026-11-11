"""sensor：今日事件数、峰值、最近一次事件、已处理帧数。"""
from __future__ import annotations

from homeassistant.components.sensor import SensorEntity, SensorStateClass
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant, callback
from homeassistant.helpers.device_registry import DeviceInfo
from homeassistant.helpers.dispatcher import async_dispatcher_connect
from homeassistant.helpers.entity_platform import AddEntitiesCallback

from .const import CONF_DEVICE, DEFAULT_DEVICE, DOMAIN, SIGNAL_EVENT


async def async_setup_entry(
    hass: HomeAssistant, entry: ConfigEntry, async_add_entities: AddEntitiesCallback
) -> None:
    holder = hass.data[DOMAIN][entry.entry_id]
    cfg, store = holder["config"], holder["store"]
    async_add_entities(
        [
            CountSensor(hass, entry, cfg, store),
            PeakSensor(hass, entry, cfg, store),
            LastEventSensor(hass, entry, cfg, store),
            FramesSensor(hass, entry, cfg, store),
        ]
    )


class _Base(SensorEntity):
    _attr_has_entity_name = True

    def __init__(self, hass, entry: ConfigEntry, cfg: dict, store, key: str, name: str):
        self.hass = hass
        self._store = store
        self._signal = f"{SIGNAL_EVENT}_{entry.entry_id}"
        self._attr_unique_id = f"{entry.entry_id}_{key}"
        self._attr_name = name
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

    @property
    def native_value(self):
        return self._store.summary()[self._key]

    _key = "count"


class CountSensor(_Base):
    _attr_state_class = SensorStateClass.MEASUREMENT
    _attr_native_unit_of_measurement = "次"
    _key = "count"

    def __init__(self, *args):
        super().__init__(*args, "count", "今日事件")


class PeakSensor(_Base):
    _attr_state_class = SensorStateClass.MEASUREMENT
    _key = "peak"

    def __init__(self, *args):
        super().__init__(*args, "peak", "今日峰值")


class FramesSensor(_Base):
    _attr_state_class = SensorStateClass.MEASUREMENT
    _attr_native_unit_of_measurement = "帧"
    _key = "frames"

    def __init__(self, *args):
        super().__init__(*args, "frames", "已处理帧")


class LastEventSensor(_Base):
    _key = "last"

    def __init__(self, *args):
        super().__init__(*args, "last", "最近一次事件")

    @property
    def native_value(self):
        last = self._store.summary()["last"]
        return last["start"] if last else None

    @property
    def extra_state_attributes(self):
        last = self._store.summary()["last"]
        if not last:
            return {}
        return {k: v for k, v in last.items() if k != "start"}
