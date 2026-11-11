package com.mihome.console

import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 场景页：scene/script 卡片点击运行，automation 行可启停。
 */
class PageScenes(private val main: MainActivity, private val theme: Theme) {

    val root = ScrollView(main)

    private val inner = LinearLayout(main)
    private val sceneSection: LinearLayout
    private val sceneList: LinearLayout
    private val autoSection: LinearLayout
    private val autoList: LinearLayout
    private val emptyHint: LinearLayout

    init {
        root.setBackgroundColor(theme.bg)
        inner.orientation = LinearLayout.VERTICAL
        inner.setPadding(theme.dp(20), theme.dp(16), theme.dp(20), theme.dp(104))
        root.addView(inner)

        inner.addView(theme.label("场景", 24, theme.text, true), theme.margin(0, 0, 0, 2))
        inner.addView(theme.label("一键运行 HA 场景与脚本，管理自动化开关。", 12, theme.muted), theme.margin(0, 0, 0, 14))

        sceneSection = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        sceneSection.addView(theme.label("场景 · 脚本", 15, theme.text, true), theme.margin(0, 0, 0, 8))
        sceneList = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL }
        sceneSection.addView(sceneList)
        inner.addView(sceneSection, theme.margin(0, 0, 0, 12))

        autoSection = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        autoSection.addView(theme.label("自动化", 15, theme.text, true), theme.margin(0, 0, 0, 8))
        autoList = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL }
        autoSection.addView(autoList)
        inner.addView(autoSection, theme.margin(0, 0, 0, 12))

        emptyHint = theme.card().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(theme.dp(24), theme.dp(28), theme.dp(24), theme.dp(28))
        }
        emptyHint.addView(
            theme.icon(R.drawable.ic_scene, theme.accent, 40),
            LinearLayout.LayoutParams(theme.dp(40), theme.dp(40)).apply { gravity = Gravity.CENTER_HORIZONTAL; setMargins(0, 0, 0, theme.dp(12)) }
        )
        emptyHint.addView(
            theme.label("还没有场景或自动化", 16, theme.text, true),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL; setMargins(0, 0, 0, theme.dp(6)) }
        )
        emptyHint.addView(
            theme.label("在 Home Assistant 中创建场景、脚本或自动化后，这里就能一键运行。", 12, theme.muted).apply { gravity = Gravity.CENTER },
            theme.margin(0, 0, 0, 0)
        )
        inner.addView(emptyHint, theme.margin(0, 4, 0, 0))
    }

    fun update(entities: List<Entity>) {
        val scenes = entities.filter { it.domain == "scene" || it.domain == "script" }
        val autos = entities.filter { it.domain == "automation" }

        sceneList.removeAllViews()
        if (scenes.isEmpty()) sceneSection.visibility = View.GONE else {
            sceneSection.visibility = View.VISIBLE
            scenes.forEach { e -> sceneList.addView(runCard(e), theme.margin(0, 0, 0, 10)) }
        }

        autoList.removeAllViews()
        if (autos.isEmpty()) autoSection.visibility = View.GONE else {
            autoSection.visibility = View.VISIBLE
            autos.forEach { e -> autoList.addView(autoRow(e), theme.margin(0, 0, 0, 10)) }
        }

        emptyHint.visibility = if (scenes.isEmpty() && autos.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun runCard(e: Entity): LinearLayout = LinearLayout(main).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(theme.dp(14), theme.dp(12), theme.dp(14), theme.dp(12))
        background = theme.cardBg()
        setOnClickListener { main.toggle(e) }
        addView(theme.iconCircle(theme.iconRes(e.domain), theme.accent, theme.accentSoft, 40, 20), LinearLayout.LayoutParams(theme.dp(40), theme.dp(40)))
        val col = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL }
        col.addView(
            theme.label(e.name, 14, theme.text, true).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        col.addView(theme.label(if (e.domain == "scene") "场景 · 点击运行" else "脚本 · 点击运行", 11, theme.muted), theme.margin(0, 2, 0, 0))
        addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(theme.dp(12), 0, theme.dp(4), 0) })
        addView(theme.icon(R.drawable.ic_chevron, theme.iconOff, 18), LinearLayout.LayoutParams(theme.dp(18), theme.dp(18)))
    }

    private fun autoRow(e: Entity): LinearLayout = LinearLayout(main).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(theme.dp(14), theme.dp(12), theme.dp(14), theme.dp(12))
        background = theme.cardBg()
        addView(
            theme.iconCircle(theme.iconRes(e.domain), if (e.active) theme.accent else theme.iconOff, theme.iconBg(e.active), 40, 20),
            LinearLayout.LayoutParams(theme.dp(40), theme.dp(40))
        )
        val col = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL }
        col.addView(
            theme.label(e.name, 14, theme.text, true).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        col.addView(
            theme.label(if (e.state == "on") "已启用" else "已停用", 11, if (e.state == "on") theme.accent else theme.muted),
            theme.margin(0, 2, 0, 0)
        )
        addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(theme.dp(12), 0, theme.dp(10), 0) })
        val toggle = theme.button(if (e.state == "on") "停用" else "启用", e.state != "on")
        toggle.setOnClickListener { main.toggle(e) }
        addView(toggle, LinearLayout.LayoutParams(theme.dp(72), theme.dp(36)))
    }
}
