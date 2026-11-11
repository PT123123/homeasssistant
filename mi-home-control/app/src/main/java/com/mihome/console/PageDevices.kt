package com.mihome.console

import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 设备页：搜索 + 房间筛选 + 设备列表。分组展示「米家云设备 / 小爱音箱」与「Home Assistant」。
 */
class PageDevices(private val main: MainActivity, private val theme: Theme) {

    val root = ScrollView(main)

    private val inner = LinearLayout(main)
    private val countLabel: TextView
    private val searchInput: EditText
    private val chipsInner: LinearLayout
    private val listCard: LinearLayout
    private val list: LinearLayout
    private val emptyHint: TextView

    private var areaFilter: String? = null
    private var query = ""
    private var lastEntities: List<Entity> = emptyList()
    private var lastAreas: Map<String, String> = emptyMap()
    private var lastMiDevices: List<MiDevice> = emptyList()
    private var lastMiSpeakers: List<MiSpeaker> = emptyList()

    init {
        root.setBackgroundColor(theme.bg)
        inner.orientation = LinearLayout.VERTICAL
        inner.setPadding(theme.dp(20), theme.dp(16), theme.dp(20), theme.dp(104))
        root.addView(inner)

        inner.addView(theme.label("设备", 24, theme.text, true), theme.margin(0, 0, 0, 2))
        countLabel = theme.label("", 12, theme.muted)
        inner.addView(countLabel, theme.margin(0, 0, 0, 14))

        val searchRow = LinearLayout(main).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = theme.rounded(theme.field, 14f)
            setPadding(theme.dp(14), 0, theme.dp(14), 0)
        }
        searchRow.addView(theme.icon(R.drawable.ic_search, theme.muted, 18), LinearLayout.LayoutParams(theme.dp(18), theme.dp(18)))
        searchInput = EditText(main).apply {
            hint = "搜索设备名称"
            setHintTextColor(theme.muted)
            setTextColor(theme.text)
            textSize = 14f
            background = null
            setSingleLine(true)
            setPadding(theme.dp(10), theme.dp(11), 0, theme.dp(11))
        }
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim() ?: ""
                renderList()
            }
        })
        searchRow.addView(searchInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        inner.addView(searchRow, theme.margin(0, 0, 0, 12))

        val chipsScroll = HorizontalScrollView(main).apply { isHorizontalScrollBarEnabled = false }
        chipsInner = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL }
        chipsScroll.addView(chipsInner)
        inner.addView(chipsScroll, theme.margin(0, 0, 0, 12))

        listCard = theme.card().apply { setPadding(theme.dp(6), theme.dp(4), theme.dp(6), theme.dp(4)) }
        list = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL }
        listCard.addView(list)
        inner.addView(listCard)

        emptyHint = theme.label("", 13, theme.muted).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, theme.dp(28), 0, theme.dp(28))
        }
        inner.addView(emptyHint)
    }

    fun update(entities: List<Entity>, areas: Map<String, String>, miDevices: List<MiDevice>, miSpeakers: List<MiSpeaker>) {
        lastEntities = entities
        lastAreas = areas
        lastMiDevices = miDevices
        lastMiSpeakers = miSpeakers
        val miCount = miDevices.size + miSpeakers.size
        countLabel.text = when {
            miCount > 0 && entities.any { it.isDevice } -> "米家 ${miCount} 台 · HA ${entities.count { it.isDevice }} 台"
            miCount > 0 -> "米家云端 ${miCount} 台设备"
            else -> "${entities.count { it.isDevice }} 台可控设备"
        }
        renderChips()
        renderList()
    }

    fun setAreaFilter(name: String) {
        areaFilter = if (areaFilter == name) null else name
        renderChips()
        renderList()
    }

    private fun areaOf(e: Entity): String = lastAreas[e.id]?.takeIf { it.isNotBlank() } ?: "未分配"

    private fun areaOfMi(d: MiDevice): String = d.room.takeIf { it.isNotBlank() } ?: "未分配"

    private fun renderChips() {
        chipsInner.removeAllViews()
        chipsInner.addView(chip("全部", areaFilter == null) {
            areaFilter = null
            renderChips()
            renderList()
        }, chipParams())
        val rooms = linkedSetOf<String>()
        lastEntities.filter { it.isDevice }.forEach { rooms.add(areaOf(it)) }
        lastMiDevices.forEach { rooms.add(areaOfMi(it)) }
        rooms.sortedWith(compareBy({ it == "未分配" }, { it })).forEach { room ->
            chipsInner.addView(chip(room, areaFilter == room) { setAreaFilter(room) }, chipParams())
        }
    }

    private fun chip(title: String, selected: Boolean, onClick: () -> Unit): TextView = TextView(main).apply {
        text = title
        textSize = 12f
        setPadding(theme.dp(14), theme.dp(7), theme.dp(14), theme.dp(7))
        background = theme.rounded(if (selected) theme.accent else theme.surfaceSoft, 18f)
        setTextColor(if (selected) theme.onAccent else theme.muted)
        if (selected) setTypeface(typeface, Typeface.BOLD)
        setOnClickListener { onClick() }
    }

    private fun chipParams() = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        setMargins(0, 0, theme.dp(8), 0)
    }

    private fun sectionHeader(title: String): TextView = TextView(main).apply {
        text = title
        textSize = 12f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(theme.muted)
        setPadding(theme.dp(12), theme.dp(10), theme.dp(12), theme.dp(4))
    }

    private fun matchQuery(vararg texts: String): Boolean =
        query.isBlank() || texts.any { it.lowercase().contains(query.lowercase()) }

    private fun renderList() {
        val miDevices = lastMiDevices
            .filter { matchQuery(it.name, it.model, it.room) }
            .filter { areaFilter == null || areaOfMi(it) == areaFilter }
            .sortedWith(compareBy({ areaOfMi(it) == "未分配" }, { areaOfMi(it) }, { it.name }))
        val miSpeakers = lastMiSpeakers.filter { matchQuery(it.name, "小爱") }
        val haDevices = lastEntities
            .filter { it.isDevice }
            .filter { areaFilter == null || areaOf(it) == areaFilter }
            .filter { matchQuery(it.name, it.id) }
            .sortedWith(
                compareBy(
                    { areaOf(it) == "未分配" },
                    { areaOf(it) },
                    { Entity.DOMAIN_ORDER.indexOf(it.domain).let { i -> if (i < 0) 99 else i } },
                    { it.name }
                )
            )

        list.removeAllViews()
        if (miDevices.isEmpty() && miSpeakers.isEmpty() && haDevices.isEmpty()) {
            listCard.visibility = View.GONE
            emptyHint.text = when {
                main.miStatus == MiStatus.LOGGED_OUT && lastEntities.isEmpty() ->
                    "连接 Home Assistant 或登录小米账号后，设备会出现在这里。"
                lastEntities.isEmpty() -> "连接 Home Assistant 后，设备会出现在这里。"
                else -> "没有匹配的设备。"
            }
            emptyHint.visibility = View.VISIBLE
            return
        }
        listCard.visibility = View.VISIBLE
        emptyHint.visibility = View.GONE

        var first = true
        if (miDevices.isNotEmpty() || miSpeakers.isNotEmpty()) {
            list.addView(sectionHeader("米家云设备"))
            first = false
        }
        miDevices.forEachIndexed { index, d ->
            if (index > 0 || miSpeakers.isNotEmpty()) addDivider()
            list.addView(rowMi(d))
        }
        miSpeakers.forEachIndexed { index, s ->
            if (index > 0) addDivider()
            list.addView(rowSpeaker(s))
        }
        if (haDevices.isNotEmpty()) {
            list.addView(sectionHeader("Home Assistant"))
            haDevices.forEachIndexed { index, e ->
                if (index > 0) addDivider()
                list.addView(rowHa(e))
            }
        }
    }

    private fun addDivider() {
        list.addView(
            View(main).apply { setBackgroundColor(theme.divider) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, theme.dp(1)).apply { setMargins(theme.dp(56), 0, theme.dp(12), 0) }
        )
    }

    private fun rowMi(d: MiDevice): LinearLayout = LinearLayout(main).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(theme.dp(10), theme.dp(10), theme.dp(10), theme.dp(10))
        background = theme.rounded(Color.TRANSPARENT, 12f)
        setOnClickListener { main.openMiSheet(d) }
        setOnLongClickListener {
            main.showMiMenu(this, d)
            true
        }
        val active = d.isOnline && main.miPowerOn(d)
        addView(
            theme.iconCircle(MiSpecRepo.miIcon(d.model, d.urn), theme.iconTint(active), theme.iconBg(active), 38, 19),
            LinearLayout.LayoutParams(theme.dp(38), theme.dp(38))
        )
        val col = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL }
        col.addView(
            theme.label(d.name, 14, theme.text, true).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        col.addView(
            theme.label(miSummary(d), 11, if (active) theme.accent else theme.muted).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            },
            theme.margin(0, 2, 0, 0)
        )
        addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(theme.dp(10), 0, theme.dp(4), 0) })
        addView(theme.icon(R.drawable.ic_chevron, theme.iconOff, 18), LinearLayout.LayoutParams(theme.dp(18), theme.dp(18)))
    }

    private fun miSummary(d: MiDevice): String {
        if (!d.isOnline) return "离线"
        val spec = main.miSpecOf(d)
        val parts = mutableListOf<String>()
        if (main.miPowerOn(d)) parts.add("已开启")
        spec?.interestingProps()?.firstOrNull { it.name == "temperature" || it.name == "current-temperature" }?.let { p ->
            (main.miPropValue(d.did, p.siid, p.piid) as? Number)?.let { parts.add("${MiSpecRepo.formatNumber(it)}℃") }
        }
        spec?.interestingProps()?.firstOrNull { it.name == "relative-humidity" || it.name == "humidity" }?.let { p ->
            (main.miPropValue(d.did, p.siid, p.piid) as? Number)?.let { parts.add("湿度 ${MiSpecRepo.formatNumber(it)}%") }
        }
        spec?.interestingProps()?.firstOrNull { it.name == "battery-level" }?.let { p ->
            (main.miPropValue(d.did, p.siid, p.piid) as? Number)?.let { parts.add("电量 ${MiSpecRepo.formatNumber(it)}%") }
        }
        if (parts.isEmpty()) {
            if (d.isOldDevice) parts.add("云端只读")
            else if (d.room.isNotBlank()) parts.add(d.room)
            else parts.add(d.model)
        }
        return parts.joinToString(" · ")
    }

    private fun rowSpeaker(s: MiSpeaker): LinearLayout = LinearLayout(main).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(theme.dp(10), theme.dp(10), theme.dp(10), theme.dp(10))
        background = theme.rounded(Color.TRANSPARENT, 12f)
        setOnClickListener { main.openMiSpeaker(s) }
        addView(
            theme.iconCircle(R.drawable.ic_media, theme.accent, theme.accentSoft, 38, 19),
            LinearLayout.LayoutParams(theme.dp(38), theme.dp(38))
        )
        val col = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL }
        col.addView(
            theme.label(s.name, 14, theme.text, true).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        col.addView(
            theme.label("小爱音箱" + if (main.miSpeakerPlaying(s)) " · 播放中" else "", 11, theme.muted),
            theme.margin(0, 2, 0, 0)
        )
        addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(theme.dp(10), 0, theme.dp(4), 0) })
        addView(theme.icon(R.drawable.ic_chevron, theme.iconOff, 18), LinearLayout.LayoutParams(theme.dp(18), theme.dp(18)))
    }

    private fun rowHa(e: Entity): LinearLayout = LinearLayout(main).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(theme.dp(10), theme.dp(10), theme.dp(10), theme.dp(10))
        background = theme.rounded(Color.TRANSPARENT, 12f)
        setOnClickListener { main.openSheet(e) }
        setOnLongClickListener {
            main.showEntityMenu(this, e)
            true
        }
        addView(theme.iconCircle(theme.iconRes(e.domain), theme.iconTint(e.active), theme.iconBg(e.active), 38, 19), LinearLayout.LayoutParams(theme.dp(38), theme.dp(38)))
        val col = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL }
        col.addView(
            theme.label(e.name, 14, theme.text, true).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        col.addView(
            theme.label(e.stateSummary(), 11, if (e.active) theme.accent else theme.muted).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            },
            theme.margin(0, 2, 0, 0)
        )
        addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(theme.dp(10), 0, theme.dp(4), 0) })
        addView(theme.icon(R.drawable.ic_chevron, theme.iconOff, 18), LinearLayout.LayoutParams(theme.dp(18), theme.dp(18)))
    }
}
