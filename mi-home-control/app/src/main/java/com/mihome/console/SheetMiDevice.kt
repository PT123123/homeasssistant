package com.mihome.console

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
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

/**
 * 米家云设备详情浮层：按 miot spec 动态生成控制面板。
 * 可写 bool → 开关按钮；带范围数值 → 滑块；枚举 → 模式胶囊；action → 按钮；其余可读属性 → 状态行。
 * 老设备（无 spec urn）仅展示 batchdevicedatas 的云端只读状态。
 */
class SheetMiDevice(private val main: MainActivity, private val theme: Theme) {

    private class BtnAction(val title: String, val primary: Boolean, val run: () -> Unit)

    val root = FrameLayout(main).apply { visibility = View.GONE }

    private val dim = View(main)
    private val card = LinearLayout(main)
    private val bodyScroll = ScrollView(main)
    private val body = LinearLayout(main)
    private val iconFrame: FrameLayout
    private val nameView: TextView
    private val summaryView: TextView
    private var current: MiDevice? = null
    var isOpen = false
        private set

    fun currentDevice(): MiDevice? = current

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
        iconFrame = theme.iconCircle(R.drawable.ic_devices, theme.muted, theme.surfaceSoft, 44, 22)
        header.addView(iconFrame, LinearLayout.LayoutParams(theme.dp(44), theme.dp(44)))
        val col = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL }
        nameView = theme.label("", 16, theme.text, true).apply {
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        summaryView = theme.label("", 12, theme.muted).apply {
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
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

    fun open(device: MiDevice) {
        current = device
        rebuild()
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
        main.ensureMiSpec(device)
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        dim.animate().alpha(0f).setDuration(160).start()
        card.animate().translationY(theme.dp(240).toFloat()).setDuration(200).withEndAction {
            if (!isOpen) root.visibility = View.GONE
        }.start()
    }

    /** spec 拉取完成或属性刷新后由 MainActivity 回调重建 */
    fun rebuild() {
        val d = current ?: return
        body.removeAllViews()
        val spec = main.miSpecOf(d)
        nameView.text = d.name
        summaryView.text = listOf(d.model, d.room.takeIf { it.isNotBlank() }, if (d.isOnline) "在线" else "离线")
            .filterNotNull().filter { it.isNotBlank() }.joinToString(" · ")
        val active = main.miPowerOn(d)
        iconFrame.background = theme.circle(theme.iconBg(active))
        (iconFrame.getChildAt(0) as ImageView).apply {
            setImageResource(miIcon(d))
            setColorFilter(theme.iconTint(active))
        }

        if (spec == null) {
            if (d.isOldDevice) oldDeviceBody(d) else loadingBody()
            return
        }

        // 电源
        spec.powerProp()?.let { power ->
            val on = main.miPropValue(d.did, power.siid, power.piid) == true ||
                main.miPropValue(d.did, power.siid, power.piid)?.toString() == "1"
            buttonRow(
                BtnAction("开启", !on) { main.miSetPower(d, true, "已开启「${d.name}」") },
                BtnAction("关闭", on) { main.miSetPower(d, false, "已关闭「${d.name}」") }
            )
        }

        // 各服务下的可写属性（排除已单独处理的电源）
        val handled = mutableSetOf<String>()
        spec.powerProp()?.let { handled.add(it.key) }
        for (service in spec.services) {
            val controls = service.props.filter { it.writable && it.key !in handled }
            if (controls.isEmpty()) continue
            sectionTitle(service.label)
            for (prop in controls) propControl(d, spec, prop)
        }

        // action
        val actions = spec.services.flatMap { it.actions }.filter { it.ins.isEmpty() }
        if (actions.isNotEmpty()) {
            sectionTitle("操作")
            actions.chunked(3).forEach { group ->
                buttonRow(*group.map { a ->
                    BtnAction(a.label, a.name == "start-clean" || a.name == "play") {
                        main.miDoAction(d, a, "已执行「${a.label}」")
                    }
                }.toTypedArray())
            }
        }

        // 状态
        val states = spec.interestingProps().filter { it.readable && !it.writable }
        if (states.isNotEmpty()) {
            sectionTitle("状态")
            var shown = 0
            for (prop in states) {
                if (shown >= 10) break
                val value = main.miPropValue(d.did, prop.siid, prop.piid)
                if (value == null || value == JSONObject.NULL) continue
                val row = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL }
                row.addView(theme.label(prop.label, 13, theme.muted), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(theme.label(spec.valueText(prop, value), 13, theme.text, true))
                body.addView(row, theme.margin(0, 5, 0, 5))
                shown++
            }
            if (shown == 0) body.addView(theme.label("暂无状态数据，稍后自动刷新。", 12, theme.muted), theme.margin(0, 4, 0, 4))
        }
    }

    private fun loadingBody() {
        body.addView(theme.label("正在读取设备描述（miot spec）…", 13, theme.muted), theme.margin(0, 12, 0, 12))
        body.addView(theme.label("如果长时间未出现控制项，说明该设备暂无公开 spec。", 12, theme.muted))
    }

    private fun oldDeviceBody(d: MiDevice) {
        buttonRow(BtnAction("刷新云端状态", true) { main.miRefreshNow() })
        sectionTitle("云端状态（老设备只读）")
        val values = main.miOldDeviceValues(d.did)
        if (values.isEmpty()) {
            body.addView(theme.label("该设备没有 miot spec，仅支持查看云端缓存的少量状态。", 12, theme.muted), theme.margin(0, 4, 0, 4))
            return
        }
        values.entries.take(12).forEach { (key, value) ->
            val row = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(theme.label(key, 13, theme.muted), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(theme.label(value.toString(), 13, theme.text, true))
            body.addView(row, theme.margin(0, 5, 0, 5))
        }
    }

    private fun propControl(d: MiDevice, spec: MiSpec, prop: MiProp) {
        when {
            prop.format == "bool" -> {
                val on = main.miPropValue(d.did, prop.siid, prop.piid) == true
                buttonRow(
                    BtnAction("${prop.label} · 开", !on) { main.miSetProp(d, prop, true, "${prop.label} 开") },
                    BtnAction("${prop.label} · 关", on) { main.miSetProp(d, prop, false, "${prop.label} 关") }
                )
            }
            prop.hasRange && prop.format.startsWith("uint") -> {
                sectionTitle(prop.label)
                val min = prop.min!!.toInt()
                val max = prop.max!!.toInt()
                val step = (prop.step ?: 1.0).toInt().coerceAtLeast(1)
                val raw = (main.miPropValue(d.did, prop.siid, prop.piid) as? Number)?.toDouble() ?: min.toDouble()
                val current = raw.coerceIn(prop.min!!, prop.max!!)
                body.addView(
                    rangeSlider(min, max, step, current, { v ->
                        spec.formatNumber(v) + spec.unitSuffix(prop.unit)
                    }, { v ->
                        main.miSetProp(d, prop, v, "${prop.label} ${spec.formatNumber(v)}")
                    }),
                    theme.margin(0, 0, 0, 2)
                )
            }
            prop.enums.isNotEmpty() -> {
                sectionTitle(prop.label)
                val scroll = HorizontalScrollView(main).apply { isHorizontalScrollBarEnabled = false }
                val row = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL }
                val selected = (main.miPropValue(d.did, prop.siid, prop.piid) as? Number)?.toDouble()
                for ((value, text) in prop.enums) {
                    val chip = TextView(main).apply {
                        this.text = text
                        textSize = 12f
                        setPadding(theme.dp(14), theme.dp(8), theme.dp(14), theme.dp(8))
                        val isSel = selected != null && selected == value
                        background = theme.rounded(if (isSel) theme.accent else theme.surfaceSoft, 18f)
                        setTextColor(if (isSel) theme.onAccent else theme.muted)
                        setOnClickListener { main.miSetProp(d, prop, value.toInt(), "$text") }
                    }
                    row.addView(chip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, theme.dp(8), 0) })
                }
                scroll.addView(row)
                body.addView(scroll, theme.margin(0, 0, 0, 4))
            }
            prop.format.startsWith("int") && prop.hasRange -> {
                sectionTitle(prop.label)
                val min = prop.min!!.toInt()
                val max = prop.max!!.toInt()
                val raw = (main.miPropValue(d.did, prop.siid, prop.piid) as? Number)?.toDouble() ?: prop.min
                body.addView(
                    rangeSlider(min, max, 1, raw.coerceIn(prop.min!!, prop.max!!), { v ->
                        spec.formatNumber(v) + spec.unitSuffix(prop.unit)
                    }, { v ->
                        main.miSetProp(d, prop, v, "${prop.label} ${v}")
                    }),
                    theme.margin(0, 0, 0, 2)
                )
            }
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

    /** 离散步进滑块：值域 [min,max]、步长 step，进度条以「步数」为单位 */
    private fun rangeSlider(min: Int, max: Int, step: Int, current: Double, format: (Int) -> String, onCommit: (Int) -> Unit): View {
        val row = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val steps = ((max - min).toDouble() / step).toInt().coerceAtLeast(1)
        val initial = (((current - min) / step).toInt().coerceIn(0, steps)) * step + min
        val shown = theme.label(format(initial), 12, theme.muted)
        val bar = SeekBar(main).apply {
            this.max = steps
            this.progress = ((initial - min) / step).coerceIn(0, steps)
            progressTintList = ColorStateList.valueOf(theme.accent)
            thumbTintList = ColorStateList.valueOf(theme.accent)
        }
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(b: SeekBar?, value: Int, fromUser: Boolean) {
                shown.text = format(min + value * step)
            }

            override fun onStartTrackingTouch(b: SeekBar?) {}
            override fun onStopTrackingTouch(b: SeekBar?) {
                onCommit(min + (b?.progress ?: 0) * step)
            }
        })
        row.addView(bar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(shown, LinearLayout.LayoutParams(theme.dp(64), LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(theme.dp(6), 0, 0, 0) })
        return row
    }

    fun miIcon(d: MiDevice): Int = MiSpecRepo.miIcon(d.model, d.urn)
}
