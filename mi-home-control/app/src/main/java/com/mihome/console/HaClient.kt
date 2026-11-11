package com.mihome.console

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Home Assistant REST API 客户端（零依赖，HttpURLConnection）。
 * 在工作线程调用，任何非 2xx 抛 IllegalStateException。
 */
class HaClient(private val baseUrl: String, private val token: String) {

    fun request(method: String, path: String, body: String? = null): String {
        val connection = (URL(baseUrl + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 8000
            readTimeout = 10000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "application/json")
            if (body != null) {
                doOutput = true
                outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
        }
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val result = stream?.bufferedReader()?.use { it.readText() } ?: ""
        connection.disconnect()
        if (code !in 200..299) throw IllegalStateException("HTTP $code ${result.take(180)}")
        return result
    }

    fun getStates(): List<JSONObject> {
        val array = JSONArray(request("GET", "/api/states"))
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    fun callService(domain: String, service: String, body: JSONObject) {
        request("POST", "/api/services/$domain/$service", body.toString())
    }

    /**
     * 用 /api/template 读取实体 → 房间映射（REST 无 area registry 端点）。
     * 失败抛异常，由调用方降级为“未分配”。
     */
    fun getAreas(): Map<String, String> {
        val template = "{{ {e.entity_id: (area_name(e.entity_id) or '') for e in states} | to_json }}"
        val raw = request("POST", "/api/template", JSONObject().put("template", template).toString())
        val obj = JSONObject(raw)
        val out = mutableMapOf<String, String>()
        obj.keys().forEach { key -> out[key] = obj.optString(key) }
        return out
    }
}
