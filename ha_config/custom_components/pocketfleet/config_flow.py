"""PocketFleet 配置流程：一个 entry 接收所有设备的上报。"""
from __future__ import annotations

import secrets
from typing import Any

import voluptuous as vol
from homeassistant import config_entries
from homeassistant.core import callback

from .const import CONF_OFFLINE_AFTER, CONF_WEBHOOK_ID, DEFAULT_OFFLINE_AFTER, DOMAIN


class PocketFleetFlowHandler(config_entries.ConfigFlow, domain=DOMAIN):
    VERSION = 1

    async def async_step_user(self, user_input: dict[str, Any] | None = None):
        errors: dict[str, str] = {}
        if user_input is not None:
            try:
                offline_after = int(user_input.get(CONF_OFFLINE_AFTER) or DEFAULT_OFFLINE_AFTER)
            except (TypeError, ValueError):
                offline_after = DEFAULT_OFFLINE_AFTER
            if offline_after < 20:
                errors[CONF_OFFLINE_AFTER] = "至少 20 秒"
            else:
                await self.async_set_unique_id("pocketfleet_main")
                self._abort_if_unique_id_configured()
                return self.async_create_entry(
                    title="PocketFleet 节点状态",
                    data={
                        CONF_WEBHOOK_ID: secrets.token_hex(16),
                        CONF_OFFLINE_AFTER: offline_after,
                    },
                )
        schema = vol.Schema(
            {
                vol.Required(CONF_OFFLINE_AFTER, default=DEFAULT_OFFLINE_AFTER): int,
            }
        )
        return self.async_show_form(step_id="user", data_schema=schema, errors=errors)

    @staticmethod
    @callback
    def async_get_options_flow(config_entry):
        return PocketFleetOptionsHandler(config_entry)


class PocketFleetOptionsHandler(config_entries.OptionsFlow):
    def __init__(self, entry) -> None:
        self.entry = entry

    async def async_step_init(self, user_input=None):
        if user_input is not None:
            return self.async_create_entry(title="", data=user_input)
        current = int(
            self.entry.data.get(CONF_OFFLINE_AFTER) or DEFAULT_OFFLINE_AFTER
        )
        schema = vol.Schema(
            {
                vol.Required(CONF_OFFLINE_AFTER, default=current): int,
            }
        )
        return self.async_show_form(step_id="init", data_schema=schema)
