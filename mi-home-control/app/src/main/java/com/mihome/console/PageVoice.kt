package com.mihome.console

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * 语音控制浮层：SpeechRecognizer（zh-CN）+ 自写中文指令解析 + TTS 播报。
 * 从首页语音胶囊或桌面快捷方式唤起。
 */
class PageVoice(private val main: MainActivity, private val theme: Theme) {

    val root = FrameLayout(main).apply { visibility = View.GONE }

    private val dim = View(main)
    private val card = LinearLayout(main)
    private val statusLabel: TextView
    private val cmdInput: EditText

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    var isOpen = false
        private set

    init {
        dim.setBackgroundColor(theme.dim)
        dim.setOnClickListener { close() }
        root.addView(dim, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        card.orientation = LinearLayout.VERTICAL
        card.setPadding(theme.dp(20), theme.dp(12), theme.dp(20), theme.dp(20))
        val radius = theme.dp(24).toFloat()
        card.background = GradientDrawable().apply {
            setColor(theme.surface)
            cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
        }
        root.addView(card, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        val grabber = View(main).apply {
            background = theme.rounded(if (theme.isDark) Color.rgb(72, 90, 94) else Color.rgb(212, 218, 224), 2f)
        }
        card.addView(grabber, LinearLayout.LayoutParams(theme.dp(36), theme.dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; setMargins(0, 0, 0, theme.dp(10)) })

        val headerRow = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        headerRow.addView(theme.label("语音控制", 18, theme.text, true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val closeBtn = theme.icon(R.drawable.ic_close, theme.muted, 20).apply {
            setOnClickListener { close() }
            setPadding(theme.dp(4), theme.dp(4), theme.dp(4), theme.dp(4))
        }
        headerRow.addView(closeBtn, LinearLayout.LayoutParams(theme.dp(28), theme.dp(28)))
        card.addView(headerRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, 0, theme.dp(4)) })

        val micButton = FrameLayout(main).apply {
            background = theme.circle(theme.accent)
            setOnClickListener { startListening() }
        }
        micButton.addView(theme.icon(R.drawable.ic_mic, theme.onAccent, 34), FrameLayout.LayoutParams(theme.dp(34), theme.dp(34), Gravity.CENTER))
        card.addView(micButton, LinearLayout.LayoutParams(theme.dp(84), theme.dp(84)).apply { gravity = Gravity.CENTER_HORIZONTAL; setMargins(0, theme.dp(12), 0, theme.dp(10)) })

        statusLabel = theme.label("点麦克风说话，或输入文字指令。", 13, theme.muted).apply { gravity = Gravity.CENTER }
        card.addView(statusLabel, theme.margin(8, 0, 8, 14))

        val examples = LinearLayout(main).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(theme.dp(14), theme.dp(12), theme.dp(14), theme.dp(12))
            background = theme.rounded(theme.surfaceSoft, 14f)
        }
        examples.addView(theme.label("可以这样说", 14, theme.text, true), theme.margin(0, 0, 0, 6))
        listOf(
            "打开客厅灯 / 关闭所有灯 / 打开卧室的灯",
            "把台灯调到 40% / 调到百分之六十（支持中文数字）",
            "把台灯调亮一点 / 调暗一点",
            "关上窗帘 · 扫地机回充 · 暂停扫地机",
            "开锁 / 上锁 · 电视关掉",
            "空调调到 26 度 · 空调制热 / 制冷 / 除湿 / 送风",
            "执行回家场景 · 运行晚安脚本"
        ).forEach { line -> examples.addView(theme.label("· $line", 12, theme.muted), theme.margin(0, 0, 0, 4)) }
        card.addView(examples, theme.margin(0, 0, 0, 14))

        val inputRow = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        cmdInput = theme.input("文字指令，例如：打开客厅灯", false)
        inputRow.addView(cmdInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val runBtn = theme.button("执行", true)
        runBtn.setOnClickListener {
            val value = cmdInput.text.toString().trim()
            if (value.isBlank()) message("先输入指令文字，例如 打开客厅灯") else handleUtterances(listOf(value))
        }
        inputRow.addView(runBtn, LinearLayout.LayoutParams(theme.dp(76), theme.dp(40)).apply { setMargins(theme.dp(8), 0, 0, 0) })
        card.addView(inputRow, theme.margin(0, 0, 0, 10))

        card.addView(
            theme.label("桌面长按 App 图标可使用快捷方式：语音控制 / 打开所有灯 / 关闭所有灯。", 11, theme.muted),
            theme.margin(4, 0, 4, 0)
        )

        tts = TextToSpeech(main) { ok ->
            if (ok == TextToSpeech.SUCCESS) {
                val result = tts?.setLanguage(Locale.SIMPLIFIED_CHINESE)
                ttsReady = result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED
            }
        }
    }

    fun open(autoListen: Boolean = false) {
        isOpen = true
        root.visibility = View.VISIBLE
        dim.alpha = 0f
        dim.animate().alpha(1f).setDuration(180).start()
        card.translationY = theme.dp(160).toFloat()
        card.animate().translationY(0f).setDuration(240).start()
        if (autoListen) startListening()
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        recognizer?.destroy()
        recognizer = null
        dim.animate().alpha(0f).setDuration(160).start()
        card.animate().translationY(theme.dp(160).toFloat()).setDuration(200).withEndAction {
            if (!isOpen) root.visibility = View.GONE
        }.start()
    }

    fun message(text: String) {
        statusLabel.text = text
    }

    fun runText(cmd: String) {
        handleUtterances(listOf(cmd))
    }

    fun shutdown() {
        recognizer?.destroy()
        recognizer = null
        tts?.shutdown()
        tts = null
    }

    // ---------- 语音识别 ----------

    fun startListening() {
        isOpen = true
        root.visibility = View.VISIBLE
        if (!SpeechRecognizer.isRecognitionAvailable(main)) {
            val msg = "这台手机没有可用的语音识别服务，请改用文字指令"
            message(msg)
            speak(msg)
            return
        }
        if (main.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            main.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MainActivity.REQ_MIC)
            return
        }
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(main)
        recognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                statusLabel.text = "正在聆听…请说指令"
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                statusLabel.text = "识别中…"
            }

            override fun onError(error: Int) {
                statusLabel.text = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "没听到声音，再试一次"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "缺少麦克风权限"
                    else -> "识别失败（$error），可改用文字指令"
                }
            }

            override fun onResults(results: Bundle?) {
                val heard = (results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: arrayListOf())
                    .filter { it.isNotBlank() }
                if (heard.isEmpty()) statusLabel.text = "没听清，再试一次" else handleUtterances(heard)
            }

            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val listenIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
        }
        recognizer?.startListening(listenIntent)
    }

    fun onMicPermission(granted: Boolean) {
        if (granted) startListening() else message("缺少麦克风权限，可改用文字指令")
    }

    // ---------- 指令解析与执行 ----------

    private fun handleUtterances(candidates: List<String>) {
        if (!main.isConnected()) {
            val msg = "请先到「我的」页连接 Home Assistant 再使用语音指令"
            message(msg)
            speak(msg)
            return
        }
        if (main.entities.isEmpty()) {
            message("设备列表还没加载完，正在读取…")
            main.queueCommand(candidates.first())
            main.refresh(true)
            return
        }
        val heard = candidates.first()
        for (raw in candidates) {
            val command = parseCommand(raw) ?: continue
            val targets = findTargets(command)
            if (targets.isNotEmpty()) {
                message("听到：$raw")
                executeVoice(command, targets)
                return
            }
        }
        val msg = parseCommand(heard)?.let { "没找到叫「${it.query.ifBlank { it.domainHint ?: "…" }}」的设备" }
            ?: "没听懂，可以说：打开客厅灯、关闭所有灯"
        message(msg)
        speak(msg)
    }

    private data class VoiceCommand(
        val action: String,
        val query: String,
        val domainHint: String?,
        val brightnessPct: Int? = null,
        val brightStep: Int? = null,
        val tempValue: Int? = null
    )

    private fun chineseNumberToInt(value: String): Int? {
        val digits = mapOf('零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
        if (value == "一百" || value == "百") return 100
        if (value.all { it in digits }) return value.fold(0) { acc, c -> acc * 10 + digits[c]!! }
        val tenIndex = value.indexOf('十')
        if (tenIndex >= 0) {
            val left = if (tenIndex == 0) 1 else digits[value[tenIndex - 1]] ?: return null
            val right = if (tenIndex == value.length - 1) 0 else digits[value[tenIndex + 1]] ?: return null
            return left * 10 + right
        }
        return null
    }

    private fun parseCommand(raw: String): VoiceCommand? {
        var s = raw.lowercase()
            .replace(" ", "").replace("，", "").replace(",", "").replace("。", "")
            .replace("！", "").replace("!", "").replace("？", "").replace("?", "").replace("、", "")
        var pct: Int? = null
        var temp: Int? = null
        Regex("(?:亮度)?(?:调到|调整到|调整|设置成|设置为|调成|变成)(?:百分之)?([0-9]{1,3}|[零一二两三四五六七八九十]{1,4})(%|％|度)?")
            .find(s)?.let { match ->
                val value = match.groupValues[1].toIntOrNull() ?: chineseNumberToInt(match.groupValues[1])
                if (value != null && value in 1..100) {
                    if (match.groupValues[2] == "度") temp = value else pct = value
                }
                s = s.replace(match.value, "")
            }
        if (pct == null && temp == null) {
            Regex("([0-9]{1,2})度").find(s)?.let { match ->
                match.groupValues[1].toIntOrNull()?.let { value -> if (value in 16..32) temp = value }
                s = s.replace(match.value, "")
            }
        }
        var step: Int? = null
        when {
            listOf("调亮一点", "更亮", "亮一点", "亮些", "调亮").any { s.contains(it) } -> step = 25
            listOf("调暗一点", "更暗", "暗一点", "暗些", "调暗").any { s.contains(it) } -> step = -25
        }
        if (step != null) s = s.replace(Regex("调亮一点|调暗一点|亮一点|暗一点|更亮|更暗|亮些|暗些|调亮|调暗"), "")
        var hvac: String? = null
        for (word in listOf("制热", "取暖", "制暖", "制冷", "冷气", "除湿", "抽湿", "送风", "通风")) {
            if (hvac == null && s.contains(word)) {
                hvac = when (word) {
                    "制热", "取暖", "制暖" -> "heat"
                    "制冷", "冷气" -> "cool"
                    "除湿", "抽湿" -> "dry"
                    else -> "fan_only"
                }
                s = s.replace(word, "")
            }
        }
        val dockWords = listOf("回去充电", "返回充电", "回充")
        val pauseWords = listOf("暂停", "停一下", "停下", "停止", "停")
        val offWords = listOf("关闭", "关掉", "关上", "关了")
        val onWords = listOf("打开", "开启", "启动", "开了", "执行", "运行", "触发", "开锁", "解锁")
        val action = when {
            hvac != null -> hvac!!
            dockWords.any { s.contains(it) } -> "dock"
            pauseWords.any { s.contains(it) } -> "pause"
            s.contains("开锁") || s.contains("解锁") -> "unlock"
            s.contains("上锁") -> "lock"
            offWords.any { s.contains(it) } -> "off"
            onWords.any { s.contains(it) } -> "on"
            s.contains("关") -> "off"
            s.contains("开") -> "on"
            pct != null || temp != null || step != null -> "on"
            else -> return null
        }
        (dockWords + pauseWords + listOf("开锁", "解锁", "上锁"))
            .sortedByDescending { it.length }.forEach { s = s.replace(it, "") }
        var hint: String? = null
        domainHints.keys.sortedByDescending { it.length }.forEach { key ->
            if (hint == null && s.contains(key)) {
                hint = domainHints[key]
                s = s.replace(key, "")
            }
        }
        (offWords + onWords + listOf("关", "开"))
            .sortedByDescending { it.length }.forEach { s = s.replace(it, "") }
        listOf("小爱同学", "小布同学", "小布", "请", "帮我", "我要", "麻烦", "一下", "一点", "把", "将", "我的", "那个", "这个", "那台", "这台", "所有", "全部", "都", "了", "的", "个", "嘛", "吧", "呢")
            .forEach { s = s.replace(it, "") }
        if (hint == "climate" && temp == null && pct != null && pct in 16..32) {
            temp = pct
            pct = null
        }
        return VoiceCommand(action, s, hint, pct, step, temp)
    }

    private fun findTargets(command: VoiceCommand): List<Entity> {
        if (main.entities.isEmpty()) return emptyList()
        var pool = main.entities
        if (command.action == "pause") pool = pool.filter { it.domain in setOf("vacuum", "media_player") }
        if (command.domainHint != null) pool = pool.filter { it.domain == command.domainHint }
        val query = command.query
        if (query.isBlank()) {
            if (command.domainHint == null && command.action !in setOf("dock", "pause", "lock", "unlock", "heat", "cool", "dry", "fan_only")) return emptyList()
            return when (command.action) {
                "dock" -> pool.filter { it.domain == "vacuum" }
                "pause" -> pool
                "lock", "unlock" -> pool.filter { it.domain == "lock" }
                "heat", "cool", "dry", "fan_only" -> pool.filter { it.domain == "climate" }
                else -> pool.filter { it.domain !in setOf("scene", "script", "button", "automation", "lock") }
            }
        }
        pool.filter { it.normName().contains(query) }.let { if (it.isNotEmpty()) return it }
        pool.filter { it.normName().length >= 2 && query.contains(it.normName()) }.let { if (it.isNotEmpty()) return it }
        return pool.filter { it.id.lowercase().contains(query) }
    }

    private fun executeVoice(command: VoiceCommand, targets: List<Entity>) {
        val groups = targets.groupBy { it.domain }
        if (groups.isEmpty()) {
            message("没找到要控制的设备")
            return
        }
        var remaining = groups.size
        var failures = 0
        groups.forEach { (domain, group) ->
            val body = JSONObject().put("entity_id", JSONArray(group.map { it.id }))
            var service: String
            when {
                domain == "climate" && (command.tempValue != null || command.action in setOf("heat", "cool", "dry", "fan_only")) -> {
                    service = if (command.tempValue != null) "set_temperature" else "set_hvac_mode"
                    if (command.tempValue != null) body.put("temperature", command.tempValue) else body.put("hvac_mode", command.action)
                }
                command.action == "dock" -> service = "return_to_base"
                command.action == "pause" -> service = "pause"
                domain == "lock" -> service = if (command.action == "off") "lock" else "unlock"
                domain == "button" -> service = "press"
                domain == "cover" && command.action == "off" -> service = "close_cover"
                domain == "cover" -> service = "open_cover"
                command.action == "off" -> service = "turn_off"
                else -> service = "turn_on"
            }
            if (domain == "light" && command.brightnessPct != null) body.put("brightness_pct", command.brightnessPct)
            if (domain == "light" && command.brightStep != null) body.put("brightness_step_pct", command.brightStep)
            main.callService(domain, service, body, null) { ok ->
                if (!ok) failures++
                remaining--
                if (remaining == 0) {
                    val names = targets.map { it.name }.distinct().take(2).joinToString("、") +
                        if (targets.size > 2) " 等 ${targets.size} 个设备" else ""
                    val verb = when {
                        command.tempValue != null -> "已设为 ${command.tempValue}度"
                        command.action == "heat" -> "已切换制热"
                        command.action == "cool" -> "已切换制冷"
                        command.action == "dry" -> "已切换除湿"
                        command.action == "fan_only" -> "已切换送风"
                        command.brightnessPct != null -> "已调到 ${command.brightnessPct}%"
                        command.brightStep != null -> if (command.brightStep > 0) "已调亮" else "已调暗"
                        command.action == "off" -> "已关闭"
                        command.action == "dock" -> "已回充"
                        command.action == "pause" -> "已暂停"
                        command.action == "lock" -> "已上锁"
                        command.action == "unlock" -> "已开锁"
                        else -> "已打开"
                    }
                    val msg = if (failures == 0) "$verb $names" else "$verb $names（$failures 组失败）"
                    message(msg)
                    speak(msg)
                }
            }
        }
    }

    private fun speak(value: String) {
        if (ttsReady) tts?.speak(value, TextToSpeech.QUEUE_FLUSH, null, "mhc")
    }

    companion object {
        private val domainHints = mapOf(
            "扫地机器人" to "vacuum", "扫地机" to "vacuum", "扫拖" to "vacuum",
            "窗帘" to "cover", "卷帘" to "cover", "遮阳" to "cover", "帘" to "cover",
            "风扇" to "fan", "吊扇" to "fan",
            "插座" to "switch", "排插" to "switch", "插线板" to "switch", "开关" to "switch",
            "门锁" to "lock", "锁" to "lock",
            "灯" to "light",
            "场景" to "scene", "脚本" to "script", "自动化" to "automation", "按钮" to "button",
            "电视" to "media_player", "音响" to "media_player", "音箱" to "media_player", "播放器" to "media_player", "投影" to "media_player",
            "空调" to "climate", "地暖" to "climate"
        )
    }
}
