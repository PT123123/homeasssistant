"""小米摄像头分析集成（由 xiaomicamera 项目迁入）。

分工：米家控制台 App / xiaomicamera-cpp 在各自端跑运动分析，把事件 POST 到
本集成注册的 webhook；本集成负责入库（落盘持久化）、暴露 camera / binary_sensor /
sensor 实体、触发自动化事件、生成日报/周报，并提供 Agent bundle HTTP 契约
（/api/xiaomi_camera/bundle，schema 与 xiaomicamera-cpp 的 AGENT_IO.md 对齐）。
集成本身不需要访问小米云，也不要求 HA 服务端能直连摄像头。
"""
from __future__ import annotations

import logging
import secrets
from pathlib import Path

from aiohttp import web
from homeassistant.components import webhook
from homeassistant.components.http import HomeAssistantView
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant
from homeassistant.helpers.dispatcher import async_dispatcher_send

from .const import (
    ATTR_DAYS,
    BUNDLE_URL,
    CONF_COOLDOWN,
    CONF_DEVICE,
    CONF_WEBHOOK_ID,
    DEFAULT_COOLDOWN,
    DEFAULT_DEVICE,
    DOMAIN,
    EVENT_MOTION,
    EVENT_REPORT_GENERATED,
    EVENTS_DIRNAME,
    HISTORY_DAYS,
    PLATFORMS,
    REPORT_FILENAME,
    SERVICE_GENERATE_REPORT,
    SESSION_GAP_SEC,
    SIGNAL_EVENT,
    VERSION,
    WEEK_FILENAME,
)
from .event_store import EventStore

_LOGGER = logging.getLogger(__name__)


def signal_for(entry_id: str) -> str:
    return f"{SIGNAL_EVENT}_{entry_id}"


class BundleView(HomeAssistantView):
    """GET /api/xiaomi_camera/bundle?days=7 —— 下游 AI 的自包含分析结果契约。"""

    url = BUNDLE_URL
    name = "api:xiaomi_camera:bundle"
    requires_auth = True

    def __init__(self, stores: list[EventStore]) -> None:
        self._stores = stores

    async def get(self, request: web.Request) -> web.Response:
        try:
            days = min(30, max(1, int(request.query.get("days", "7"))))
        except ValueError:
            days = 7
        bundles = [store.agent_bundle(days) for store in self._stores]
        if len(bundles) == 1:
            return self.json(bundles[0])
        return self.json({"bundles": bundles})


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
        events_dir=Path(hass.config.path(EVENTS_DIRNAME)),
        history_days=HISTORY_DAYS,
        session_gap_sec=SESSION_GAP_SEC,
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
        holder = hass.data[DOMAIN].get(entry.entry_id) or next(
            iter(hass.data[DOMAIN].values()), None
        )
        if holder is None:
            return
        days = max(1, min(30, int(call.data.get(ATTR_DAYS, 1) or 1)))
        if days > 1:
            filename = WEEK_FILENAME
        else:
            filename = REPORT_FILENAME
        target = Path(hass.config.path("www", filename))
        store: EventStore = holder["store"]

        def write() -> str:
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(
                store.week_report_html(days) if days > 1 else store.report_html(),
                encoding="utf-8",
            )
            return filename

        filename = await hass.async_add_executor_job(write)
        hass.bus.async_fire(
            EVENT_REPORT_GENERATED,
            {
                "days": days,
                "path": str(target),
                "url": f"/local/{filename}",
            },
        )

    if not hass.services.has_service(DOMAIN, SERVICE_GENERATE_REPORT):
        hass.services.async_register(DOMAIN, SERVICE_GENERATE_REPORT, generate_report)

    # Agent bundle 端点：每次 unload/reload 重建视图（视图列表跟随当前 entries）
    stores = [h["store"] for h in hass.data[DOMAIN].values()]
    hass.http.register_view(BundleView(stores))

    await hass.config_entries.async_forward_entry_setups(entry, PLATFORMS)
    _LOGGER.info(
        "xiaomi_camera v%s 就绪：webhook /api/webhook/%s · 日报 /local/%s · Agent bundle %s",
        VERSION,
        webhook_id,
        REPORT_FILENAME,
        BUNDLE_URL,
    )
    return True


async def async_unload_entry(hass: HomeAssistant, entry: ConfigEntry) -> None:
    holder = hass.data.get(DOMAIN, {}).pop(entry.entry_id, None)
    if holder:
        webhook.async_unregister(hass, holder["webhook_id"])
    ok = await hass.config_entries.async_unload_platforms(entry, PLATFORMS)
    if not hass.data.get(DOMAIN):
        hass.services.async_remove(DOMAIN, SERVICE_GENERATE_REPORT)
    return ok
