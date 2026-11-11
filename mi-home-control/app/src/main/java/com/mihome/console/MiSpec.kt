package com.mihome.console

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 米家设备 / 小爱音箱的内存模型。
 */
class MiDevice(
    val did: String,
    val name: String,
    val model: String,
    val urn: String,
    val isOnline: Boolean,
    val room: String,
    val parentId: String,
    val pid: String
) {
    /** 无 miot spec urn 的老设备（云端只读） */
    val isOldDevice: Boolean get() = urn.isBlank()

    /** 常用磁贴 / 收藏用的统一 id */
    val favId: String get() = "mi:$did"

    companion object {
        fun fromJson(o: JSONObject): MiDevice = MiDevice(
            did = o.optString("did"),
            name = o.optString("name").ifBlank { o.optString("model") },
            model = o.optString("model"),
            urn = o.optString("spec_type").ifBlank { o.optString("urn") },
            isOnline = o.optBoolean("isOnline", true),
            room = o.optString("room_name"),
            parentId = o.optString("parent_id"),
            pid = o.optString("pid")
        )

        /** device_list 里 pid=21 且 parent_id 出现在 did 中的子设备不展示（照 hass-xiaomi-miot is_hide） */
        fun isHidden(o: JSONObject): Boolean {
            if (o.optString("pid") != "21") return false
            val parent = o.optString("parent_id")
            return parent.isNotEmpty() && o.optString("did").contains(parent)
        }
    }
}

class MiSpeaker(
    val deviceID: String,
    val did: String,
    val name: String,
    val address: String
) {
    val favId: String get() = "mi:speaker:$deviceID"

    companion object {
        fun fromJson(o: JSONObject): MiSpeaker = MiSpeaker(
            deviceID = o.optString("deviceID"),
            did = o.optString("miotDID"),
            name = o.optString("alias").ifBlank { o.optString("name") },
            address = o.optString("address")
        )
    }
}

/**
 * miot spec 里的一个属性描述（来自 miot-spec.org instance JSON）。
 * name 是 urn 第三段英文标识（on / brightness / target-temperature…），
 * label 优先取 spec 自带的中文 description。
 */
class MiProp(
    val siid: Int,
    val piid: Int,
    val name: String,
    val label: String,
    val format: String,
    val readable: Boolean,
    val writable: Boolean,
    val min: Double?,
    val max: Double?,
    val step: Double?,
    val enums: List<Pair<Double, String>>,
    val unit: String
) {
    val key: String get() = "$siid:$piid"
    val hasRange: Boolean get() = min != null && max != null && max > min
}

class MiAction(val siid: Int, val aiid: Int, val name: String, val label: String, val ins: List<Int>)

class MiService(val iid: Int, val name: String, val label: String, val props: List<MiProp>, val actions: List<MiAction>)

/**
 * 一台设备的 miot spec 描述，负责：可读/可写属性分类、电源属性定位、
 * 轮询属性挑选、值与模式的中文展示。
 */
class MiSpec(val type: String, val model: String, val services: List<MiService>) {

    private val allProps: List<MiProp> = services.flatMap { it.props }

    fun powerProp(): MiProp? =
        allProps.firstOrNull { it.name == "on" && it.format == "bool" && it.writable }

    fun writableProps(): List<MiProp> = allProps.filter { it.writable }

    /** 轮询/展示用的属性：可写属性 + 白名单内常见可读属性 */
    fun interestingProps(): List<MiProp> = allProps.filter {
        it.writable || (it.readable && it.name in POLL_NAMES)
    }

    fun enumText(prop: MiProp, value: Double): String =
        prop.enums.firstOrNull { it.first == value }?.second ?: value.toString()

    fun valueText(prop: MiProp, value: Any?): String {
        if (value == null || value == JSONObject.NULL) return "—"
        return when {
            prop.format == "bool" -> if (value == true || value.toString() == "true" || value.toString() == "1") "开" else "关"
            prop.enums.isNotEmpty() && value is Number -> enumText(prop, value.toDouble())
            value is Number -> formatNumber(value) + unitSuffix(prop.unit)
            else -> value.toString()
        }
    }

    fun unitSuffix(unit: String): String = when (unit) {
        "celsius", "℃" -> "℃"
        "percentage", "%" -> "%"
        "kelvin" -> "K"
        "minutes" -> " 分钟"
        "hours" -> " 小时"
        "days" -> " 天"
        "watt" -> " W"
        "lux" -> " lx"
        "µg/m³", "ug/m3" -> " µg/m³"
        "mg/m³" -> " mg/m³"
        "ppm" -> " ppm"
        else -> ""
    }

    fun formatNumber(v: Number): String = MiSpecRepo.formatNumber(v)

    companion object {
        /** 轮询白名单：这些名字的可读属性对用户有意义，其余可读属性不上报也省流量 */
        private val POLL_NAMES = setOf(
            "on", "brightness", "color-temperature", "mode", "target-temperature", "temperature",
            "current-temperature", "relative-humidity", "humidity", "fan-level", "wind-level",
            "speed-level", "volume", "mute", "battery-level", "status", "fault", "switch-state",
            "charging-state", "current-position", "target-position", "motor-status",
            "pm2.5-density", "pm10-density", "co2-density", "filter-life-level", "illumination",
            "lock-state", "open-state", "contact-state", "water-level", "usage", "power-consumption",
            "electric-power", "voltage", "electric-current", "air-quality", "temperature-humidity"
        )

        fun parse(json: JSONObject): MiSpec {
            val services = mutableListOf<MiService>()
            val arr = json.optJSONArray("services") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val sName = urnName(s.optString("type"))
                val props = mutableListOf<MiProp>()
                val pArr = s.optJSONArray("properties") ?: JSONArray()
                for (p in 0 until pArr.length()) {
                    val o = pArr.optJSONObject(p) ?: continue
                    val access = mutableListOf<String>()
                    val aArr = o.optJSONArray("access") ?: JSONArray()
                    for (a in 0 until aArr.length()) access.add(aArr.optString(a))
                    val range = o.optJSONArray("value-range")
                    val list = mutableListOf<Pair<Double, String>>()
                    val lArr = o.optJSONArray("value-list")
                    if (lArr != null) {
                        for (v in 0 until lArr.length()) {
                            val item = lArr.optJSONObject(v) ?: continue
                            list.add(item.optDouble("value") to item.optString("description"))
                        }
                    }
                    props.add(
                        MiProp(
                            siid = s.optInt("iid"),
                            piid = o.optInt("iid"),
                            name = urnName(o.optString("type")).ifBlank { o.optString("name") },
                            label = o.optString("description").ifBlank { MiSpecRepo.labelOf(urnName(o.optString("type"))) },
                            format = o.optString("format"),
                            readable = access.contains("read"),
                            writable = access.contains("write"),
                            min = range?.optDouble(0),
                            max = range?.optDouble(1),
                            step = range?.optDouble(2),
                            enums = list,
                            unit = o.optString("unit")
                        )
                    )
                }
                val actions = mutableListOf<MiAction>()
                val aAct = s.optJSONArray("actions") ?: JSONArray()
                for (a in 0 until aAct.length()) {
                    val o = aAct.optJSONObject(a) ?: continue
                    val ins = mutableListOf<Int>()
                    val iArr = o.optJSONArray("in") ?: JSONArray()
                    for (v in 0 until iArr.length()) ins.add(iArr.optInt(v))
                    actions.add(
                        MiAction(
                            siid = s.optInt("iid"),
                            aiid = o.optInt("iid"),
                            name = urnName(o.optString("type")).ifBlank { o.optString("name") },
                            label = o.optString("description").ifBlank { MiSpecRepo.actionLabel(urnName(o.optString("type"))) },
                            ins = ins
                        )
                    )
                }
                services.add(
                    MiService(
                        iid = s.optInt("iid"),
                        name = sName,
                        label = s.optString("description").ifBlank { MiSpecRepo.serviceLabel(sName) },
                        props = props,
                        actions = actions
                    )
                )
            }
            return MiSpec(json.optString("type"), json.optString("model"), services)
        }

        private fun urnName(urn: String): String {
            val parts = urn.split(":")
            return if (parts.size >= 4) parts[3] else ""
        }
    }
}

/**
 * spec 描述的拉取与磁盘缓存（miot-spec.org 公开接口，无需鉴权）。
 */
object MiSpecRepo {

    private const val TTL_MS = 7L * 24 * 3600 * 1000

    /** 取设备 spec：命中缓存直接用，否则联网拉取（阻塞，worker 线程调用） */
    fun fetch(cacheDir: File, urn: String): MiSpec? {
        if (urn.isBlank()) return null
        val file = cacheFile(cacheDir, urn)
        if (file.exists() && System.currentTimeMillis() - file.lastModified() < TTL_MS) {
            try {
                return MiSpec.parse(JSONObject(file.readText()))
            } catch (e: Exception) {
                file.delete()
            }
        }
        val body = try {
            val conn = URL("https://miot-spec.org/miot-spec-v2/instance?type=$urn").openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 10000
            conn.requestMethod = "GET"
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            conn.disconnect()
            if (code !in 200..299) return null
            text
        } catch (e: Exception) {
            return null
        }
        return try {
            val obj = JSONObject(body)
            cacheDir.mkdirs()
            file.writeText(obj.toString())
            MiSpec.parse(obj)
        } catch (e: Exception) {
            null
        }
    }

    fun cacheFile(cacheDir: File, urn: String): File =
        File(cacheDir, "mi_spec_${urn.replace(Regex("[^A-Za-z0-9._-]"), "_")}.json")

    fun formatNumber(v: Number): String {
        val d = v.toDouble()
        return if (d % 1.0 == 0.0) d.toLong().toString() else String.format(java.util.Locale.CHINA, "%.1f", d)
    }

    /** 按 model/urn 关键词挑设备图标（设备页与浮层共用） */
    fun miIcon(model: String, urn: String): Int {
        val key = "$model $urn".lowercase()
        return when {
            "light" in key -> R.drawable.ic_light
            "aircondition" in key || "air-conditioner" in key || "ac.partner" in key -> R.drawable.ic_thermostat
            "vacuum" in key -> R.drawable.ic_vacuum
            "fan" in key -> R.drawable.ic_fan
            "curtain" in key || "window" in key || "cover" in key -> R.drawable.ic_cover
            "speaker" in key -> R.drawable.ic_media
            "lock" in key -> R.drawable.ic_lock
            "plug" in key || "switch" in key || "outlet" in key || "socket" in key -> R.drawable.ic_switch
            "waterheater" in key || "water-heater" in key || "kettle" in key -> R.drawable.ic_thermostat
            "sensor" in key || "thermo" in key || "hygro" in key -> R.drawable.ic_home
            else -> R.drawable.ic_devices
        }
    }

    // ---------- 中文标签兜底（spec 的 description 缺失时用） ----------

    fun labelOf(name: String): String = when (name) {
        "on" -> "开关"
        "switch-state" -> "开关状态"
        "brightness" -> "亮度"
        "color-temperature" -> "色温"
        "color" -> "彩光"
        "mode" -> "模式"
        "target-temperature" -> "目标温度"
        "temperature" -> "温度"
        "current-temperature" -> "室温"
        "relative-humidity" -> "湿度"
        "humidity" -> "湿度"
        "fan-level" -> "风速"
        "wind-level" -> "风速"
        "speed-level" -> "档位"
        "volume" -> "音量"
        "mute" -> "静音"
        "battery-level" -> "电量"
        "status" -> "状态"
        "fault" -> "故障"
        "charging-state" -> "充电状态"
        "current-position" -> "当前位置"
        "target-position" -> "目标位置"
        "motor-status" -> "电机状态"
        "pm2.5-density" -> "PM2.5"
        "pm10-density" -> "PM10"
        "co2-density" -> "CO₂"
        "filter-life-level" -> "滤芯寿命"
        "illumination" -> "光照"
        "lock-state" -> "锁状态"
        "open-state" -> "开合状态"
        "power-consumption" -> "耗电量"
        "electric-power" -> "功率"
        "voltage" -> "电压"
        "electric-current" -> "电流"
        else -> name
    }

    fun serviceLabel(name: String): String = when (name) {
        "light" -> "灯光"
        "switch" -> "开关"
        "air-conditioner" -> "空调"
        "fan" -> "风扇"
        "fan-control" -> "送风"
        "heater" -> "取暖"
        "humidifier" -> "加湿"
        "dehumidifier" -> "除湿"
        "vacuum" -> "扫地机"
        "curtain" -> "窗帘"
        "motor-controller" -> "电机"
        "window-opener" -> "开窗器"
        "speaker" -> "音箱"
        "microphone" -> "麦克风"
        "play-control" -> "播放控制"
        "audio-volume" -> "音量"
        "intelligent-speaker" -> "小爱语音"
        "air-purifier" -> "净化器"
        "air-monitor" -> "空气检测"
        "temperature-humidity-sensor" -> "温湿度计"
        "environment" -> "环境"
        "battery" -> "电池"
        "indicator-light" -> "指示灯"
        "physical-controls-locked" -> "童锁"
        "filter" -> "滤芯"
        "camera-control" -> "摄像头"
        "door" -> "门锁"
        "lock" -> "门锁"
        "sensor" -> "传感器"
        "device-information" -> "设备信息"
        "network" -> "网络"
        "thermostat" -> "温控器"
        "kettle" -> "电水壶"
        "oven" -> "烤箱"
        "washing-machine" -> "洗衣机"
        "fridge" -> "冰箱"
        "water-heater" -> "热水器"
        "television" -> "电视"
        "STB" -> "机顶盒"
        else -> name
    }

    fun actionLabel(name: String): String = when (name) {
        "toggle" -> "切换"
        "start-clean" -> "开始清扫"
        "stop-clean" -> "停止清扫"
        "pause-clean" -> "暂停清扫"
        "continue-clean" -> "继续清扫"
        "return-home" -> "回充"
        "start-charge" -> "回充"
        "locate" -> "定位"
        "play" -> "播放"
        "pause" -> "暂停"
        "stop" -> "停止"
        "next" -> "下一曲"
        "previous" -> "上一曲"
        "play-text" -> "播报文字"
        "execute-text-directive" -> "执行指令"
        "wake-up" -> "唤醒"
        "brightness-up" -> "亮度+"
        "brightness-down" -> "亮度-"
        "fan-up" -> "风速+"
        "fan-down" -> "风速-"
        "open" -> "打开"
        "close" -> "关闭"
        "reset-filter-life" -> "重置滤芯"
        "cancel-physical-controls-locked" -> "解除童锁"
        "set-physical-controls-locked" -> "开启童锁"
        else -> name
    }
}
