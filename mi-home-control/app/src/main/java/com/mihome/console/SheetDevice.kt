package com.mihome.console

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import org.json.JSONObject
import java.util.Locale

/**
 * 设备详情浮层：按域生成控制面板（亮度/色温、模式/温度、开合、音量、风速、锁具、扫地机等）。
 */
class SheetDevice(private val main: MainActivity, private val theme: Theme) {

    private class BtnAction(val title: String, val primary: Boolean, val run: () -> Unit)

    val root = FrameLayout(main).apply { visibility = View.GONE }

    private val dim = View(main)
    private val card = LinearLayout(main)
    private val bodyScroll = ScrollView(main)
    private val body = LinearLayout(main)
    private val iconFrame: FrameLayout
    private val nameView: TextView
    private val summaryView: TextView
    private var current: Entity? = null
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
            background = theme.rounded(if (theme.isDark) android.graphics.Color.rgb(72, 90, 94) else android.graphics.Color.rgb(212, 218, 224), 2f)
        }
        card.addView(grabber, LinearLayout.LayoutParams(theme.dp(36), theme.dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; setMargins(0, 0, 0, theme.dp(12)) })

        val header = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        iconFrame = theme.iconCircle(R.drawable.ic_home, theme.muted, theme.surfaceSoft, 44, 22)
        header.addView(iconFrame, LinearLayout.LayoutParams(theme.dp(44), theme.dp(44)))
        val col = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL }
        nameView = theme.label("", 16, theme.text, true).apply {
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        summaryView = theme.label("", 12, theme.muted).apply {
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        col.addView(nameView)
        col.addView(summaryView, theme.margin(0, 2, 0, 0))
        header.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(theme.dp(12), 0, theme.dp(8), 0) })
        val closeBtn = theme.icon(R.drawable.ic_close, theme.muted, 20).apply { setOnClickListener { close() } }
        header.addView(closeBtn, LinearLayout.LayoutParams(theme.dp(28), theme.dp(28)))
        card.addView(header, theme.margin(0, 8, 0, 4))

        body.orientation = LinearLayout.VERTICAL
        bodyScroll.addView(body)
        card.addView(bodyScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    fun open(e: Entity) {
        current = e
        buildBody(e)
        bodyScroll.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        root.visibility = View.VISIBLE
        isOpen = true
        dim.alpha = 0f
        dim.animate().alpha(1f).setDuration(180).start()
        card.translationY = theme.dp(240).toFloat()
        card.animate().translationY(0f).setDuration(240).start()
        card.post {
            val max = (main.resources.displayMetrics.heightPixels * 0.72f).toInt()
            if (card.height > max && bodyScroll.height > 0) {
                val overflow = card.height - max
                bodyScroll.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (bodyScroll.height - overflow).coerceAtLeast(theme.dp(120))
                )
                bodyScroll.requestLayout()
            }
        }
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        dim.animate().alpha(0f).setDuration(160).start()
        card.animate().translationY(theme.dp(240).toFloat()).setDuration(200).withEndAction {
            if (!isOpen) root.visibility = View.GONE
        }.start()
    }

    // ---------- 内容构建 ----------

    private fun buildBody(e: Entity) {
        body.removeAllViews()
        iconFrame.background = theme.circle(theme.iconBg(e.active))
        (iconFrame.getChildAt(0) as ImageView).apply {
            setImageResource(theme.iconRes(e.domain))
            setColorFilter(theme.iconTint(e.active))
        }
        nameView.text = e.name
        summaryView.text = "${e.stateSummary()} · ${e.id}"
        when (e.domain) {
            "light" -> lightBody(e)
            "climate" -> climateBody(e)
            "cover" -> coverBody(e)
            "media_player" -> mediaBody(e)
            "fan" -> fanBody(e)
            "vacuum" -> vacuumBody(e)
            "lock" -> lockBody(e)
            "automation" -> binaryBody(e, "启用", "停用")
            else -> binaryBody(e, "开启", "关闭")
        }
    }

    private fun sectionTitle(text: String) {
        body.addView(theme.label(text, 13, theme.muted, true), theme.margin(0, 12, 0, 6))
    }

    private fun buttonRow(vararg actions: BtnAction) {
        val row = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL }
        actions.forEachIndexed { index, action ->
            val btn = theme.button(action.title, action.primary)
            btn.setOnClickListener { action.run() }
            row.addView(
                btn,
                LinearLayout.LayoutParams(0, theme.dp(44), 1f).apply { setMargins(0, 0, if (index < actions.size - 1) theme.dp(8) else 0, 0) }
            )
        }
        body.addView(row, theme.margin(0, 6, 0, 4))
    }

    private fun slider(min: Int, max: Int, initial: Int, format: (Int) -> String, onCommit: (Int) -> Unit): View {
        val row = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val shown = theme.label(format(initial), 12, theme.muted)
        val bar = SeekBar(main).apply {
            this.max = (max - min).coerceAtLeast(1)
            progress = (initial - min).coerceIn(0, this.max)
            progressTintList = ColorStateList.valueOf(theme.accent)
            thumbTintList = ColorStateList.valueOf(theme.accent)
        }
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(b: SeekBar?, value: Int, fromUser: Boolean) {
                shown.text = format(value + min)
            }

            override fun onStartTrackingTouch(b: SeekBar?) {}
            override fun onStopTrackingTouch(b: SeekBar?) {
                onCommit((b?.progress ?: 0) + min)
            }
        })
        row.addView(bar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(shown, LinearLayout.LayoutParams(theme.dp(56), LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(theme.dp(6), 0, 0, 0) })
        return row
    }

    private fun binaryBody(e: Entity, onLabel: String, offLabel: String) {
        if (e.domain in setOf("scene", "script", "button")) {
            buttonRow(BtnAction(if (e.domain == "button") "按下" else "运行", true) { main.toggle(e) })
        } else {
            buttonRow(
                BtnAction(onLabel, e.state != "on") {
                    main.callService(e.domain, "turn_on", JSONObject().put("entity_id", e.id), "已开启「${e.name}」")
                },
                BtnAction(offLabel, e.state == "on") {
                    main.callService(e.domain, "turn_off", JSONObject().put("entity_id", e.id), "已关闭「${e.name}」")
                }
            )
        }
    }

    private fun lightBody(e: Entity) {
        buttonRow(
            BtnAction("开启", e.state != "on") {
                main.callService("light", "turn_on", JSONObject().put("entity_id", e.id), "已开启「${e.name}」")
            },
            BtnAction("关闭", e.state == "on") {
                main.callService("light", "turn_off", JSONObject().put("entity_id", e.id), "已关闭「${e.name}」")
            }
        )
        val features = e.attrs.optInt("supported_features", 0)
        if ((features and 1 != 0) || e.attrs.has("brightness")) {
            sectionTitle("亮度")
            body.addView(
                slider(0, 255, e.attrs.optInt("brightness", 255), { "${it * 100 / 255}%" }) { value ->
                    if (value == 0) {
                        main.callService("light", "turn_off", JSONObject().put("entity_id", e.id), "已关闭「${e.name}」")
                    } else {
                        main.callService("light", "turn_on", JSONObject().put("entity_id", e.id).put("brightness", value), null)
                    }
                },
                theme.margin(0, 0, 0, 2)
            )
        }
        val minK = e.attrs.optInt("min_color_temp_kelvin", e.attrs.optInt("min_kelvin", -1))
        val maxK = e.attrs.optInt("max_color_temp_kelvin", e.attrs.optInt("max_kelvin", -1))
        if (e.attrs.has("color_temp_kelvin") && minK in 1000..12000 && maxK in 1000..12000) {
            sectionTitle("色温")
            body.addView(
                slider(minK, maxK, e.attrs.optInt("color_temp_kelvin", (minK + maxK) / 2), { "$it K" }) { value ->
                    main.callService("light", "turn_on", JSONObject().put("entity_id", e.id).put("color_temp_kelvin", value), null)
                },
                theme.margin(0, 0, 0, 2)
            )
        }
    }

    private fun climateBody(e: Entity) {
        val modes = e.attrs.optJSONArray("hvac_modes")
        if (modes != null && modes.length() > 0) {
            sectionTitle("模式")
            val scroll = HorizontalScrollView(main).apply { isHorizontalScrollBarEnabled = false }
            val row = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL }
            for (i in 0 until modes.length()) {
                val mode = modes.optString(i)
                row.addView(modeChip(e, mode), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, theme.dp(8), 0) })
            }
            scroll.addView(row)
            body.addView(scroll, theme.margin(0, 0, 0, 4))
        }
        sectionTitle("温度")
        body.addView(tempStepper(e), theme.margin(0, 0, 0, 6))
        buttonRow(
            BtnAction("开启", e.state in setOf("off", "unavailable", "unknown")) {
                main.callService("climate", "turn_on", JSONObject().put("entity_id", e.id), "已开启「${e.name}」")
            },
            BtnAction("关闭", e.state !in setOf("off", "unavailable", "unknown")) {
                main.callService("climate", "turn_off", JSONObject().put("entity_id", e.id), "已关闭「${e.name}」")
            }
        )
    }

    private fun modeChip(e: Entity, mode: String): TextView = TextView(main).apply {
        text = Entity.hvacLabel(mode)
        textSize = 12f
        setPadding(theme.dp(14), theme.dp(8), theme.dp(14), theme.dp(8))
        val selected = e.state == mode
        background = theme.rounded(if (selected) theme.accent else theme.surfaceSoft, 18f)
        setTextColor(if (selected) theme.onAccent else theme.muted)
        setOnClickListener {
            main.callService("climate", "set_hvac_mode", JSONObject().put("entity_id", e.id).put("hvac_mode", mode), "已切换${Entity.hvacLabel(mode)}")
        }
    }

    private fun tempStepper(e: Entity): View {
        val step = e.attrs.optDouble("target_temp_step", 1.0).takeIf { it > 0 } ?: 1.0
        val minT = e.attrs.optDouble("min_temp", 16.0)
        val maxT = e.attrs.optDouble("max_temp", 30.0)
        var target = e.attrs.optDouble("temperature", Double.NaN).takeIf { !it.isNaN() }
            ?: e.attrs.optDouble("current_temperature", 24.0)
        val row = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val shown = theme.label("${Entity.formatTemp(target)}°", 20, theme.text, true)
        fun adjust(up: Boolean) {
            val next = (target + if (up) step else -step).coerceIn(minT, maxT)
            target = next
            shown.text = "${Entity.formatTemp(next)}°"
            main.callService(
                "climate", "set_temperature",
                JSONObject().put("entity_id", e.id).put("temperature", next),
                "目标 ${Entity.formatTemp(next)}°C"
            )
        }
        val minus = theme.button("−", false).apply { setOnClickListener { adjust(false) } }
        val plus = theme.button("+", false).apply { setOnClickListener { adjust(true) } }
        row.addView(minus, LinearLayout.LayoutParams(theme.dp(56), theme.dp(48)))
        row.addView(shown, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { gravity = Gravity.CENTER })
        row.addView(plus, LinearLayout.LayoutParams(theme.dp(56), theme.dp(48)))
        return row
    }

    private fun coverBody(e: Entity) {
        buttonRow(
            BtnAction("打开", e.state != "open") {
                main.callService("cover", "open_cover", JSONObject().put("entity_id", e.id), "正在打开「${e.name}」")
            },
            BtnAction("停止", false) {
                main.callService("cover", "stop_cover", JSONObject().put("entity_id", e.id), null)
            },
            BtnAction("关闭", e.state != "closed") {
                main.callService("cover", "close_cover", JSONObject().put("entity_id", e.id), "正在关闭「${e.name}」")
            }
        )
    }

    private fun mediaBody(e: Entity) {
        buttonRow(
            BtnAction(if (e.state == "playing") "暂停" else "播放", true) {
                main.callService("media_player", "media_play_pause", JSONObject().put("entity_id", e.id), null)
            }
        )
        if (e.attrs.has("volume_level")) {
            sectionTitle("音量")
            val volume = (e.attrs.optDouble("volume_level", 0.0) * 100).toInt()
            body.addView(
                slider(0, 100, volume, { "$it%" }) { value ->
                    main.callService("media_player", "volume_set", JSONObject().put("entity_id", e.id).put("volume_level", value / 100.0), null)
                },
                theme.margin(0, 0, 0, 2)
            )
        }
    }

    private fun fanBody(e: Entity) {
        buttonRow(
            BtnAction("开启", e.state != "on") {
                main.callService("fan", "turn_on", JSONObject().put("entity_id", e.id), "已开启「${e.name}」")
            },
            BtnAction("关闭", e.state == "on") {
                main.callService("fan", "turn_off", JSONObject().put("entity_id", e.id), "已关闭「${e.name}」")
            }
        )
        if (e.attrs.has("percentage")) {
            sectionTitle("风速")
            body.addView(
                slider(0, 100, e.attrs.optInt("percentage", 0), { "$it%" }) { value ->
                    if (value == 0) {
                        main.callService("fan", "turn_off", JSONObject().put("entity_id", e.id), null)
                    } else {
                        main.callService("fan", "set_percentage", JSONObject().put("entity_id", e.id).put("percentage", value), null)
                    }
                },
                theme.margin(0, 0, 0, 2)
            )
        }
    }

    private fun vacuumBody(e: Entity) {
        buttonRow(
            BtnAction("开始清扫", true) {
                main.callService("vacuum", "start", JSONObject().put("entity_id", e.id), "已开始清扫")
            },
            BtnAction("暂停", false) {
                main.callService("vacuum", "pause", JSONObject().put("entity_id", e.id), null)
            },
            BtnAction("回充", false) {
                main.callService("vacuum", "return_to_base", JSONObject().put("entity_id", e.id), "正在回充")
            }
        )
    }

    private fun lockBody(e: Entity) {
        buttonRow(
            BtnAction("开锁", e.state == "locked") {
                main.callService("lock", "unlock", JSONObject().put("entity_id", e.id), "已开锁「${e.name}」")
            },
            BtnAction("上锁", e.state != "locked") {
                main.callService("lock", "lock", JSONObject().put("entity_id", e.id), "已上锁「${e.name}」")
            }
        )
    }
}
