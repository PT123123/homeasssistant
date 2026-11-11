"""小米摄像头分析集成（由 xiaomicamera 项目迁入）。

分工：米家控制台 App 在手机上取流、登录、跑运动分析；本集成负责接收它上报的
事件、暴露 camera / binary_sensor / sensor 实体、触发自动化事件并生成日报。
集成本身不需要访问小米云，也不要求 HA 服务端能直连摄像头。
"""
from __future__ import annotations

import logging
import secrets
from pathlib import Path

from aiohttp import web
from homeassistant.components import webhook
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant
from homeassistant.helpers.dispatcher import async_dispatcher_send

from .const import (
    CONF_COOLDOWN,
    CONF_DEVICE,
    CONF_WEBHOOK_ID,
    DEFAULT_COOLDOWN,
    DEFAULT_DEVICE,
    DOMAIN,
    EVENT_MOTION,
    PLATFORMS,
    REPORT_FILENAME,
    SERVICE_GENERATE_REPORT,
    SIGNAL_EVENT,
)
from .event_store import EventStore

_LOGGER = logging.getLogger(__name__)


def signal_for(entry_id: str) -> str:
    return f"{SIGNAL_EVENT}_{entry_id}"


async def async_setup(hass: HomeAssistant, config: dict) -> bool:
    return True


async def async_setup_entry(hass: HomeAssistant, entry: ConfigEntry) -> bool:
    hass.data.setdefault(DOMAIN, {})
    cfg = dict(entry.data)
    webhook_id = cfg.get(CONF_WEBHOOK_ID) or secrets.token_hex(16)
    if not cfg.get(CONF_WEBHOOK_ID):
        cfg[CONF_WEBHOOK_ID] = webhook_id
        hass.config_entries.async_update_entry(entry, data=cfg)

    store = EventStore(
        device=cfg.get(CONF_DEVICE, DEFAULT_DEVICE),
        cooldown=cfg.get(CONF_COOLDOWN, DEFAULT_COOLDOWN),
    )
    hass.data[DOMAIN][entry.entry_id] = {
        "config": cfg,
        "store": store,
        "webhook_id": webhook_id,
    }

    async def handle_webhook(
        hass_: HomeAssistant, _webhook_id: str, request: web.Request
    ) -> web.Response:
        try:
            payload = await request.json()
        except Exception:
            return web.Response(status=400, text="invalid json")
        event = store.accept(payload)
        if event is None:
            return web.Response(text="ignored")
        async_dispatcher_send(hass_, signal_for(entry.entry_id))
        hass_.bus.async_fire(EVENT_MOTION, {"entry_id": entry.entry_id, **event})
        _LOGGER.debug("收到运动事件 %s", event)
        return web.Response(text="ok")

    try:
        webhook.async_register(
            hass, DOMAIN, "小米摄像头事件", webhook_id, handle_webhook, local_only=False
        )
    except TypeError:  # 旧版 HA 没有 local_only 参数
        webhook.async_register(
            hass, DOMAIN, "小米摄像头事件", webhook_id, handle_webhook
        )

    async def generate_report(call) -> None:
        holder = next(iter(hass.data[DOMAIN].values()), None)
        if holder is None:
            return
        target = Path(hass.config.path("www", REPORT_FILENAME))

        def write() -> None:
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(holder["store"].report_html(), encoding="utf-8")

        await hass.async_add_executor_job(write)
        hass.bus.async_fire(
            f"{DOMAIN}_report_generated", {"path": str(target), "url": f"/local/{REPORT_FILENAME}"}
        )

    if not hass.services.has_service(DOMAIN, SERVICE_GENERATE_REPORT):
        hass.services.async_register(DOMAIN, SERVICE_GENERATE_REPORT, generate_report)

    await hass.config_entries.async_forward_entry_setups(entry, PLATFORMS)
    _LOGGER.info(
        "xiaomi_camera 就绪：webhook /api/webhook/%s（填入 App 的「HA webhook 地址」）",
        webhook_id,
    )
    return True


async def async_unload_entry(hass: HomeAssistant, entry: ConfigEntry) -> bool:
    holder = hass.data.get(DOMAIN, {}).pop(entry.entry_id, None)
    if holder:
        webhook.async_unregister(hass, holder["webhook_id"])
    ok = await hass.config_entries.async_unload_platforms(entry, PLATFORMS)
    if not hass.data.get(DOMAIN):
        hass.services.async_remove(DOMAIN, SERVICE_GENERATE_REPORT)
    return ok
