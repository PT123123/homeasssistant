package com.mihome.console

import org.json.JSONArray
import org.json.JSONObject

/**
 * 快捷指令：一组按顺序执行的 HA 服务调用（组合指令）。
 * 例：「回家」= 开玄关灯 + 开空调 26°；「晚安」= 关所有灯 + 关窗帘。
 * 序列化存 prefs（Store.quick_commands），可注册成桌面快捷方式一键执行。
 */
data class QuickAction(
    val domain: String,     // light / switch / climate / cover / scene / script / button ...
    val service: String,    // turn_on / turn_off / set_temperature / press ...
    val entityId: String,
    val data: JSONObject? = null  // 附加参数（如 temperature: 26）
) {
    fun toJson(): JSONObject {
        val o = JSONObject().put("domain", domain).put("service", service).put("entity_id", entityId)
        if (data != null && data.length() > 0) o.put("data", data)
        return o
    }

    companion object {
        fun from(o: JSONObject): QuickAction = QuickAction(
            domain = o.optString("domain", "light"),
            service = o.optString("service", "turn_on"),
            entityId = o.optString("entity_id", ""),
            data = o.optJSONObject("data")
        )

        /** 实体名（去掉 domain 前缀 + friendly_name 化），供界面显示 */
        fun shortName(entityId: String): String =
            entityId.substringAfter('.', entityId)
    }
}

data class QuickCommand(
    val id: String,
    val name: String,
    val actions: List<QuickAction>
) {
    fun toJson(): JSONObject {
        val arr = JSONArray()
        actions.forEach { arr.put(it.toJson()) }
        return JSONObject().put("id", id).put("name", name).put("actions", arr)
    }

    /** 指令摘要：「开玄关灯 → 空调26°」 */
    fun summary(): String = actions.joinToString(" → ") {
        val extra = it.data?.optString("temperature", "")?.takeIf { t -> t.isNotBlank() }?.let { t -> " ${t}°" } ?: ""
        "${if (it.service == "turn_on") "开" else if (it.service == "turn_off") "关" else it.service} ${QuickAction.shortName(it.entityId)}$extra"
    }.ifEmpty { "（无动作）" }

    companion object {
        fun from(o: JSONObject): QuickCommand = QuickCommand(
            id = o.optString("id", "qc_${System.currentTimeMillis()}"),
            name = o.optString("name", "指令"),
            actions = o.optJSONArray("actions")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    runCatching { QuickAction.from(arr.getJSONObject(i)) }.getOrNull()
                }
            } ?: emptyList()
        )
    }
}
