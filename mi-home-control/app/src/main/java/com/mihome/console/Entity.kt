package com.mihome.console

import org.json.JSONObject

/**
 * HA 实体的轻量内存模型，每次轮询从 /api/states 的 JSONObject 解析一次。
 */
data class Entity(
    val id: String,
    val domain: String,
    val name: String,
    val state: String,
    val attrs: JSONObject
) {
    val active: Boolean = when (domain) {
        "climate" -> state !in OFFLINE_STATES
        else -> state in ACTIVE_STATES
    }

    val isDevice: Boolean get() = domain in DEVICE_DOMAINS
    val isSceneLike: Boolean get() = domain in SCENE_DOMAINS

    fun normName(): String = name.lowercase().replace(" ", "")

    fun stateSummary(): String {
        val s = state
        return when (domain) {
            "light" -> if (s == "on") "开启 · 亮度 ${attrs.optInt("brightness", 255) * 100 / 255}%" else "已关"
            "climate" -> {
                val parts = mutableListOf(stateLabel(s))
                val target = attrs.optDouble("temperature", Double.NaN)
                val cur = attrs.optDouble("current_temperature", Double.NaN)
                if (!target.isNaN()) parts.add("目标 ${formatTemp(target)}°")
                if (!cur.isNaN()) parts.add("室温 ${formatTemp(cur)}°")
                parts.joinToString(" · ")
            }
            "lock" -> when (s) {
                "locked" -> "已上锁"
                "unlocked" -> "未上锁"
                else -> stateLabel(s)
            }
            "cover" -> when (s) {
                "open" -> "已打开"
                "closed" -> "已关闭"
                else -> stateLabel(s)
            }
            "vacuum" -> when (s) {
                "cleaning" -> "清扫中"
                "docked" -> "充电中"
                "returning" -> "回充中"
                "paused" -> "已暂停"
                "error" -> "故障"
                else -> stateLabel(s)
            }
            "media_player" -> if (s == "playing") "播放中" else stateLabel(s)
            "fan" -> if (s == "on" && attrs.has("percentage")) "开启 · 风速 ${attrs.optInt("percentage", 0)}%" else if (s == "on") "开启" else stateLabel(s)
            "scene", "script", "button" -> "点按运行"
            "automation" -> if (s == "on") "已启用" else "已停用"
            else -> if (s in ACTIVE_STATES) "开启" else stateLabel(s)
        }
    }

    companion object {
        private val ACTIVE_STATES = setOf("on", "playing", "open", "unlocked")
        private val OFFLINE_STATES = setOf("off", "unavailable", "unknown")

        /** 会出现在界面上、走 /api/services 的域 */
        val SUPPORTED = setOf(
            "light", "switch", "fan", "input_boolean", "lock", "cover", "vacuum",
            "scene", "script", "automation", "button", "media_player", "climate"
        )

        /** 设备 Tab / 首页磁贴展示的域 */
        val DEVICE_DOMAINS = setOf(
            "light", "switch", "fan", "input_boolean", "lock", "cover", "vacuum",
            "climate", "media_player", "button"
        )

        /** 场景 Tab 展示的域 */
        val SCENE_DOMAINS = setOf("scene", "script", "automation")

        val DOMAIN_ORDER = listOf(
            "light", "switch", "input_boolean", "fan", "climate", "cover", "vacuum",
            "lock", "media_player", "button", "scene", "script", "automation"
        )

        fun from(json: JSONObject): Entity {
            val id = json.optString("entity_id")
            val attrs = json.optJSONObject("attributes") ?: JSONObject()
            val name = attrs.optString("friendly_name").takeIf { it.isNotBlank() }
                ?: id.substringAfter('.').replace('_', ' ')
            return Entity(id, id.substringBefore('.'), name, json.optString("state"), attrs)
        }

        fun formatTemp(value: Double): String =
            if (value % 1.0 == 0.0) value.toInt().toString() else value.toString()

        fun stateLabel(state: String): String = when (state) {
            "on", "playing", "open", "unlocked" -> "开启"
            "off", "closed", "locked", "idle", "docked", "standby" -> "关闭 / 待机"
            "heat" -> "制热"
            "cool" -> "制冷"
            "dry" -> "除湿"
            "fan_only" -> "送风"
            "heat_cool", "auto" -> "自动"
            "unavailable", "unknown" -> "离线 / 未知"
            else -> state
        }

        fun hvacLabel(mode: String): String = when (mode) {
            "heat" -> "制热"
            "cool" -> "制冷"
            "dry" -> "除湿"
            "fan_only" -> "送风"
            "heat_cool" -> "自动"
            "auto" -> "自动"
            "off" -> "关"
            else -> mode
        }

        fun weatherLabel(condition: String): String = when (condition) {
            "sunny" -> "晴"
            "clear-night" -> "晴夜"
            "partlycloudy" -> "局部多云"
            "cloudy" -> "多云"
            "rainy" -> "雨"
            "pouring" -> "大雨"
            "lightning" -> "雷"
            "lightning-rainy" -> "雷雨"
            "snowy" -> "雪"
            "snowy-rainy" -> "雨夹雪"
            "hail" -> "冰雹"
            "fog" -> "雾"
            "windy" -> "大风"
            "windy-variant" -> "大风"
            "exceptional" -> "异常天气"
            else -> condition
        }
    }
}
