package com.mihome.console

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView

/**
 * 小爱音箱浮层：播放状态、播放/暂停/上下曲（优先 miot spec，缺 spec 时走 mina ubus 兜底）、
 * 音量滑块、TTS 文字播报。
 */
class SheetMiSpeaker(private val main: MainActivity, private val theme: Theme) {

    val root = FrameLayout(main).apply { visibility = View.GONE }

    private val dim = View(main)
    private val card = LinearLayout(main)
    private val bodyScroll = ScrollView(main)
    private val body = LinearLayout(main)
    private val iconFrame: FrameLayout
    private val nameView: TextView
    private val summaryView: TextView
    private val statusView: TextView
    private var current: MiSpeaker? = null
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
        iconFrame = theme.iconCircle(R.drawable.ic_media, theme.muted, theme.surfaceSoft, 44, 22)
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

        statusView = theme.label("", 13, theme.text).apply {
            setPadding(theme.dp(2), theme.dp(8), theme.dp(2), theme.dp(4))
        }
        card.addView(statusView)

        body.orientation = LinearLayout.VERTICAL
        bodyScroll.addView(body)
        card.addView(bodyScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    fun open(speaker: MiSpeaker) {
        current = speaker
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
        main.minaRefreshStatus(speaker)
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        dim.animate().alpha(0f).setDuration(160).start()
        card.animate().translationY(theme.dp(240).toFloat()).setDuration(200).withEndAction {
            if (!isOpen) root.visibility = View.GONE
        }.start()
    }

    /** 状态拉取完成/动作执行后回调 */
    fun rebuild() {
        val s = current ?: return
        nameView.text = s.name
        summaryView.text = if (s.address.isNotBlank()) s.address else "小爱音箱"
        iconFrame.background = theme.circle(theme.iconBg(main.miSpeakerPlaying(s)))
        (iconFrame.getChildAt(0) as ImageView).apply {
            setImageResource(R.drawable.ic_media)
            setColorFilter(theme.iconTint(main.miSpeakerPlaying(s)))
        }
        statusView.text = main.miSpeakerStatusText(s)

        body.removeAllViews()

        buttonRow(
            BtnAction("播放 / 暂停", true) { main.miSpeakerPlayPause(s) },
            BtnAction("上一曲", false) { main.miSpeakerAction(s, "previous") },
            BtnAction("下一曲", false) { main.miSpeakerAction(s, "next") }
        )

        // 音量
        val volume = main.miSpeakerVolume(s)
        sectionTitle("音量")
        body.addView(
            rangeSlider(0, 100, volume, { "$it%" }) { v -> main.miSpeakerSetVolume(s, v) },
            theme.margin(0, 0, 0, 2)
        )

        // TTS 播报
        if (main.miSpeakerSupportsTts(s)) {
            sectionTitle("文字播报（TTS）")
            val input = EditText(main).apply {
                hint = "输入要让小爱念的文字"
                setHintTextColor(theme.muted)
                setTextColor(theme.text)
                textSize = 14f
                setSingleLine(true)
                setPadding(theme.dp(12), theme.dp(10), theme.dp(12), theme.dp(10))
                background = theme.rounded(theme.field, 12f)
            }
            body.addView(input, theme.margin(0, 0, 0, 8))
            buttonRow(BtnAction("播报", true) {
                val text = input.text.toString().trim()
                if (text.isNotEmpty()) main.miSpeakerTts(s, text)
            })
        } else {
            body.addView(theme.label("当前账号未取得小爱通道或设备无播报能力，仅提供基础控制。", 12, theme.muted), theme.margin(0, 6, 0, 4))
        }
    }

    private fun sectionTitle(text: String) {
        body.addView(theme.label(text, 13, theme.muted, true), theme.margin(0, 12, 0, 6))
    }

    private class BtnAction(val title: String, val primary: Boolean, val run: () -> Unit)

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

    private fun rangeSlider(min: Int, max: Int, initial: Int, format: (Int) -> String, onCommit: (Int) -> Unit): View {
        val row = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val shown = theme.label(format(initial.coerceIn(min, max)), 12, theme.muted)
        val bar = SeekBar(main).apply {
            this.max = max - min
            this.progress = initial.coerceIn(min, max) - min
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
        row.addView(shown, LinearLayout.LayoutParams(theme.dp(46), LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(theme.dp(6), 0, 0, 0) })
        return row
    }
}
