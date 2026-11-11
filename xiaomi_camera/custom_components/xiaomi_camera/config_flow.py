"""配置流：填 go2rtc 地址与流名，生成供手机 App 上报用的 webhook id。"""
from __future__ import annotations

import secrets

import voluptuous as vol
from homeassistant import config_entries
from homeassistant.data_entry_flow import FlowResult

from .const import (
    CONF_COOLDOWN,
    CONF_DEVICE,
    CONF_GO2RTC_URL,
    CONF_RTSP_URL,
    CONF_STREAM,
    CONF_WEBHOOK_ID,
    DEFAULT_COOLDOWN,
    DEFAULT_DEVICE,
    DEFAULT_GO2RTC_URL,
    DEFAULT_RTSP_URL,
    DEFAULT_STREAM,
    DOMAIN,
)


class XiaomiCameraConfigFlow(config_entries.ConfigFlow, domain=DOMAIN):
    VERSION = 1

    async def async_step_user(self, user_input=None) -> FlowResult:
        errors: dict[str, str] = {}
        if user_input is not None:
            url = str(user_input[CONF_GO2RTC_URL]).strip().rstrip("/")
            if not url.startswith(("http://", "https://")):
                errors["base"] = "invalid_url"
            else:
                device = str(user_input.get(CONF_DEVICE) or DEFAULT_DEVICE)
                await self.async_set_unique_id(device)
                self._abort_if_unique_id_configured()
                data = {
                    **user_input,
                    CONF_GO2RTC_URL: url,
                    CONF_WEBHOOK_ID: secrets.token_hex(16),
                }
                return self.async_create_entry(
                    title=f"小米摄像头 · {device}", data=data
                )

        schema = vol.Schema(
            {
                vol.Required(CONF_GO2RTC_URL, default=DEFAULT_GO2RTC_URL): str,
                vol.Required(CONF_RTSP_URL, default=DEFAULT_RTSP_URL): str,
                vol.Required(CONF_STREAM, default=DEFAULT_STREAM): str,
                vol.Required(CONF_DEVICE, default=DEFAULT_DEVICE): str,
                vol.Optional(CONF_COOLDOWN, default=DEFAULT_COOLDOWN): vol.Coerce(int),
            }
        )
        return self.async_show_form(step_id="user", data_schema=schema, errors=errors)
