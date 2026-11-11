package com.mihome.console

import android.app.Activity
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/**
 * 本机持久化：连接信息、Keystore 加密凭据（HA 令牌 + 米家账号）、离线缓存、常用设备。
 */
class Store(activity: Activity) {
    private val prefs = activity.getPreferences(Context.MODE_PRIVATE)

    // ---------- HA 连接 ----------

    fun loadUrl(): String = prefs.getString("ha_url", "") ?: ""

    fun saveUrl(value: String) {
        prefs.edit().putString("ha_url", value).apply()
    }

    fun loadRemember(): Boolean = prefs.getBoolean("remember_token", false)

    fun saveRemember(value: Boolean) {
        prefs.edit().putBoolean("remember_token", value).apply()
    }

    fun clearRemember() {
        prefs.edit().putBoolean("remember_token", false).remove("token_box").apply()
    }

    fun saveTokenEnc(plain: String): Boolean = saveEnc("token_box", plain)

    fun loadTokenEnc(): String? = loadEnc("token_box")

    // ---------- 米家账号 ----------

    fun loadMiRemember(): Boolean = prefs.getBoolean("mi_remember", false)

    fun saveMiRemember(value: Boolean) {
        prefs.edit().putBoolean("mi_remember", value).apply()
    }

    fun loadMiAccount(): String = prefs.getString("mi_account", "") ?: ""

    fun saveMiAccount(value: String) {
        prefs.edit().putString("mi_account", value).apply()
    }

    fun loadMiRegion(): String = prefs.getString("mi_region", "cn") ?: "cn"

    fun saveMiRegion(value: String) {
        prefs.edit().putString("mi_region", value).apply()
    }

    /** 米家登录态（serviceToken/ssecurity/密码等整包 JSON），Keystore 加密存储 */
    fun saveMiCred(json: String): Boolean = saveEnc("mi_cred_box", json)

    fun loadMiCred(): String? = loadEnc("mi_cred_box")

    fun clearMiCred() {
        prefs.edit().putBoolean("mi_remember", false).remove("mi_cred_box").apply()
    }

    // ---------- 通用 Keystore AES-256-GCM ----------

    private fun saveEnc(prefsKey: String, plain: String): Boolean = try {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keyStore.containsAlias(MASTER_KEY)) {
            val generator = javax.crypto.KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(
                KeyGenParameterSpec.Builder(MASTER_KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            generator.generateKey()
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keyStore.getKey(MASTER_KEY, null))
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        prefs.edit()
            .putString(prefsKey, Base64.getEncoder().encodeToString(cipher.iv) + ":" + Base64.getEncoder().encodeToString(encrypted))
            .apply()
        true
    } catch (e: Exception) {
        false
    }

    private fun loadEnc(prefsKey: String): String? {
        val stored = prefs.getString(prefsKey, null) ?: return null
        return try {
            val parts = stored.split(":")
            if (parts.size != 2) return null
            val iv = Base64.getDecoder().decode(parts[0])
            val encrypted = Base64.getDecoder().decode(parts[1])
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keyStore.getKey(MASTER_KEY, null), GCMParameterSpec(128, iv))
            String(cipher.doFinal(encrypted))
        } catch (e: Exception) {
            null
        }
    }

    // ---------- 常用设备 ----------

    fun loadFavorites(): MutableSet<String> {
        val raw = prefs.getString("favorites", null) ?: return mutableSetOf()
        return try {
            val array = JSONArray(raw)
            val out = mutableSetOf<String>()
            for (i in 0 until array.length()) out.add(array.getString(i))
            out
        } catch (e: Exception) {
            mutableSetOf()
        }
    }

    fun saveFavorites(ids: Set<String>) {
        prefs.edit().putString("favorites", JSONArray(ids.toList()).toString()).apply()
    }

    // ---------- 快捷指令 ----------

    fun loadQuickCommands(): MutableList<QuickCommand> {
        val raw = prefs.getString("quick_commands", null) ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            val out = mutableListOf<QuickCommand>()
            for (i in 0 until arr.length()) {
                runCatching { out.add(QuickCommand.from(arr.getJSONObject(i))) }
            }
            out
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    fun saveQuickCommands(commands: List<QuickCommand>) {
        val arr = JSONArray()
        commands.forEach { arr.put(it.toJson()) }
        prefs.edit().putString("quick_commands", arr.toString()).apply()
    }

    // ---------- 离线缓存（HA） ----------

    data class CacheData(
        val timeLabel: String,
        val entities: List<Entity>,
        val areas: Map<String, String>,
        val weather: Entity?
    )

    fun saveCache(entities: List<Entity>, areas: Map<String, String>, weather: Entity?) {
        try {
            val trimmed = JSONArray()
            for (e in entities) {
                val keep = JSONObject()
                for (key in CACHE_ATTRS) if (e.attrs.has(key)) keep.put(key, e.attrs.get(key))
                trimmed.put(
                    JSONObject()
                        .put("entity_id", e.id)
                        .put("state", e.state)
                        .put("attributes", keep)
                )
            }
            prefs.edit()
                .putString("cached_entities", trimmed.toString())
                .putString("cached_areas", JSONObject(areas).toString())
                .putString("cached_weather", weather?.let {
                    JSONObject().put("entity_id", it.id).put("state", it.state).put("attributes", it.attrs).toString()
                } ?: "")
                .putLong("cached_time", System.currentTimeMillis())
                .apply()
        } catch (e: Exception) {
            // 缓存失败不影响在线功能
        }
    }

    fun loadCache(): CacheData? {
        val raw = prefs.getString("cached_entities", null) ?: return null
        val time = prefs.getLong("cached_time", 0L)
        if (time <= 0) return null
        return try {
            val array = JSONArray(raw)
            val list = mutableListOf<Entity>()
            for (i in 0 until array.length()) list.add(Entity.from(array.getJSONObject(i)))
            val areas = mutableMapOf<String, String>()
            prefs.getString("cached_areas", null)?.let {
                val obj = JSONObject(it)
                obj.keys().forEach { key -> areas[key] = obj.optString(key) }
            }
            val weather = prefs.getString("cached_weather", null)
                ?.takeIf { it.isNotBlank() }?.let { runCatching { Entity.from(JSONObject(it)) }.getOrNull() }
            CacheData(formatTime(time), list, areas, weather)
        } catch (e: Exception) {
            null
        }
    }

    fun clearCache() {
        prefs.edit()
            .remove("cached_entities").remove("cached_areas").remove("cached_weather").remove("cached_time")
            .remove("mi_cached_devices").remove("mi_cached_props").remove("mi_cached_speakers").remove("mi_cached_time")
            .apply()
    }

    fun cacheTime(): Long = prefs.getLong("cached_time", 0L)

    // ---------- 离线缓存（米家云） ----------

    fun saveMiCache(devices: String, props: String, speakers: String) {
        try {
            prefs.edit()
                .putString("mi_cached_devices", devices)
                .putString("mi_cached_props", props)
                .putString("mi_cached_speakers", speakers)
                .putLong("mi_cached_time", System.currentTimeMillis())
                .apply()
        } catch (e: Exception) {
        }
    }

    fun loadMiDevices(): String? = prefs.getString("mi_cached_devices", null)

    fun loadMiProps(): String? = prefs.getString("mi_cached_props", null)

    fun loadMiSpeakers(): String? = prefs.getString("mi_cached_speakers", null)

    fun miCacheTime(): Long = prefs.getLong("mi_cached_time", 0L)

    private fun formatTime(millis: Long): String =
        SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(millis))

    companion object {
        private const val MASTER_KEY = "mhc_token_master"
        private val CACHE_ATTRS = listOf(
            "friendly_name", "brightness", "color_temp_kelvin",
            "min_color_temp_kelvin", "max_color_temp_kelvin", "min_kelvin", "max_kelvin",
            "current_temperature", "temperature", "min_temp", "max_temp", "target_temp_step",
            "supported_features", "hvac_modes", "volume_level", "percentage", "percentage_step",
            "device_class", "hvac_action"
        )
    }
}
