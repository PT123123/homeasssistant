"""PocketFleet 节点状态集成。

接收 PocketFleet 安卓节点的 webhook 上报（type=fleet_node），为每台设备动态生成：
  binary_sensor.pocketfleet_<设备>_online   节点在线（online/busy 为开，offline/超时为关）
  sensor.pocketfleet_<设备>_task            当前任务（无任务为 空闲）
  sensor.pocketfleet_<设备>_last_seen       最近一次心跳时间
设备首次上报时自动注册，无需预先配置；超过 offline_after_sec 未收到心跳视为离线。
"""
from __future__ import annotations

import logging
import secrets
import time
from datetime import timedelta

from aiohttp import web
from homeassistant.components import webhook
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant, callback
from homeassistant.helpers.dispatcher import async_dispatcher_send
from homeassistant.helpers.event import async_track_time_interval

from .const import (
    CONF_OFFLINE_AFTER,
    CONF_WEBHOOK_ID,
    DEFAULT_OFFLINE_AFTER,
    DOMAIN,
    SIGNAL_NODE,
    SIGNAL_NODE_ADDED,
)

_LOGGER = logging.getLogger(__name__)

PLATFORMS = ["binary_sensor", "sensor"]


def slug(value: str) -> str:
    keep = [c.lower() if c.isalnum() else "_" for c in value]
    out = "".join(keep).strip("_")
    return "_".join(part for part in out.split("_") if part) or "node"


async def async_setup(hass: HomeAssistant, config: dict) -> bool:
    hass.data.setdefault(DOMAIN, {})
    return True


async def async_setup_entry(hass: HomeAssistant, entry: ConfigEntry) -> bool:
    _LOGGER.info("pocketfleet async_setup_entry begin (entry %s)", entry.entry_id)
    offline_after = int(entry.data.get(CONF_OFFLINE_AFTER) or DEFAULT_OFFLINE_AFTER)
    webhook_id = entry.data.get(CONF_WEBHOOK_ID) or secrets.token_hex(16)
    if not entry.data.get(CONF_WEBHOOK_ID):
        hass.config_entries.async_update_entry(
            entry, data={**entry.data, CONF_WEBHOOK_ID: webhook_id}
        )

    store = {
        "devices": {},   # device -> {state, task, last_seen, slug}
        "known": set(),  # 已生成实体的 device slug
        "offline_after": offline_after,
    }
    hass.data.setdefault(DOMAIN, {})
    hass.data[DOMAIN][entry.entry_id] = {
        "store": store,
        "webhook_id": webhook_id,
    }

    async def handle_webhook(_hass: HomeAssistant, _wid: str, request: web.Request) -> web.Response:
        # HA 2026 要求 handler 为 async 并直接返回 Response
        return await _handle_async(hass, entry, store, request)

    try:
        webhook.async_register(
            hass, DOMAIN, "PocketFleet 节点状态", webhook_id, handle_webhook, local_only=False
        )
    except TypeError:
        webhook.async_register(hass, DOMAIN, "PocketFleet 节点状态", webhook_id, handle_webhook)

    @callback
    def _check_offline(_now) -> None:
        now = time.time()
        changed = []
        for device, record in list(store["devices"].items()):
            if (
                record["state"] != "offline"
                and now - record["last_seen"] > store["offline_after"]
            ):
                record["state"] = "offline"
                changed.append(device)
        for device in changed:
            async_dispatcher_send(hass, SIGNAL_NODE.format(slug=slug(device)), device, store["devices"][device])

    entry.async_on_unload(
        async_track_time_interval(hass, _check_offline, timedelta(seconds=20))
    )

    entry.async_on_unload(
        entry.add_update_listener(_reload_on_options)
    )
    await hass.config_entries.async_forward_entry_setups(entry, PLATFORMS)
    _LOGGER.info(
        "pocketfleet 就绪：webhook /api/webhook/%s（填入 PocketFleet APK 的 HA 上报地址）",
        webhook_id,
    )
    return True


async def _handle_async(hass: HomeAssistant, entry: ConfigEntry, store: dict, request: web.Request) -> web.Response:
    try:
        payload = await request.json()
    except Exception:
        return web.Response(status=400, text="invalid json")
    if not isinstance(payload, dict) or payload.get("type") != "fleet_node":
        return web.Response(text="ignored")
    device = str(payload.get("device") or "node").strip()
    state = str(payload.get("node_state") or "online")
    task = payload.get("task")
    if not isinstance(task, str):
        task = ""
    key = slug(device)
    now = time.time()
    is_new = key not in store["known"]
    record = store["devices"].setdefault(
        device, {"state": state, "task": task, "last_seen": now, "slug": key}
    )
    record.update({"state": state, "task": task, "last_seen": now})
    if is_new:
        store["known"].add(key)
        async_dispatcher_send(hass, SIGNAL_NODE_ADDED, device)
    async_dispatcher_send(hass, SIGNAL_NODE.format(slug=key), device, record)
    return web.Response(text="ok")


async def async_unload_entry(hass: HomeAssistant, entry: ConfigEntry) -> bool:
    holder = hass.data[DOMAIN].pop(entry.entry_id, None)
    if holder:
        try:
            webhook.async_unregister(hass, holder["webhook_id"])
        except Exception:
            pass
    return await hass.config_entries.async_unload_platforms(entry, PLATFORMS)


@callback
def _reload_on_options(hass: HomeAssistant, entry: ConfigEntry) -> None:
    hass.async_create_task(hass.config_entries.async_reload(entry.entry_id))
