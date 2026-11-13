"""sensor：今日事件数、峰值、最近一次事件、已处理帧数，以及
今日时间线（24h 分布/活跃段/区域）与近 7 天趋势两个分析传感器（v0.9.0）。

时间线传感器的 attributes 是仪表盘「今日分析」卡片与模板的数据源，
字段口径见 event_store.EventStore.day_stats / week_stats。
"""
from __future__ import annotations

from homeassistant.components.sensor import SensorEntity, SensorStateClass
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant, callback
from homeassistant.helpers.device_registry import DeviceInfo
from homeassistant.helpers.dispatcher import async_dispatcher_connect
from homeassistant.helpers.entity_platform import AddEntitiesCallback

from .const import (
    CONF_DEVICE,
    DEFAULT_DEVICE,
    DOMAIN,
    HISTORY_DAYS,
    SIGNAL_EVENT,
)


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
            TodayTimelineSensor(hass, entry, cfg, store),
            WeekSensor(hass, entry, cfg, store),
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


class TodayTimelineSensor(_Base):
    """今日分析总览：state=今日事件数，attributes 带 24h 分布/活跃段/区域/最长事件。

    这里的「活跃段」是 cpp 时序聚类的 HA 等价物（按事件间隔聚类；
    HA 拿不到画面指纹，摆放阶段识别仍属 PC 端分析器职责）。
    """

    _attr_state_class = SensorStateClass.MEASUREMENT
    _attr_native_unit_of_measurement = "次"

    def __init__(self, *args):
        super().__init__(*args, "timeline", "今日时间线")

    @property
    def native_value(self):
        return self._store.day_stats()["count"]

    @property
    def extra_state_attributes(self):
        return self._store.day_stats()

    @property
    def icon(self):
        return "mdi:chart-timeline-variant"


class WeekSensor(_Base):
    """近 7 天趋势：state=7 天总事件数，attributes 带每天 count/active_sec/peak。"""

    _attr_state_class = SensorStateClass.MEASUREMENT
    _attr_native_unit_of_measurement = "次"

    def __init__(self, *args):
        super().__init__(*args, "week", "近7天趋势")

    @property
    def native_value(self):
        return sum(d["count"] for d in self._store.week_stats(HISTORY_DAYS))

    @property
    def extra_state_attributes(self):
        return {
            "days": self._store.week_stats(HISTORY_DAYS),
            "device": self._store.device,
        }

    @property
    def icon(self):
        return "mdi:calendar-week"
