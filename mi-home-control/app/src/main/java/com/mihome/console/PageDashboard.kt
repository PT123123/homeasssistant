package com.mihome.console

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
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
import java.util.Calendar

/**
 * 首页：问候 + 状态胶囊 + 天气、语音入口、场景快捷、房间卡片、常用设备、按房间分区的设备磁贴。
 * 磁贴原地更新：只有结构（开/关状态、滑条可用性、房间、常用）变化才整体重建。
 */
class PageDashboard(private val main: MainActivity, private val theme: Theme) {

    val root = ScrollView(main)

    private val inner = LinearLayout(main)
    private val greetingView: TextView
    private val statusPill: TextView
    private val weatherRow: LinearLayout
    private val weatherLabel: TextView
    private val banner: TextView
    private val onboarding: LinearLayout
    private val sceneSection: LinearLayout
    private val sceneRowInner: LinearLayout
    private val quickSection: LinearLayout
    private val quickRowInner: LinearLayout
    private val roomSection: LinearLayout
    private val roomRowInner: LinearLayout
    private val favSection: LinearLayout
    private val favGrid: LinearLayout
    private val roomGrid: LinearLayout

    private val tiles = mutableMapOf<String, Tile>()
    private val miTiles = mutableMapOf<String, MiTile>()
    private var lastStructure = ""
    private var lastArgs: Args? = null
    private var suppressed = false

    private data class Args(
        val entities: List<Entity>,
        val areas: Map<String, String>,
        val weather: Entity?,
        val status: MainActivity.Status,
        val statusExtra: String
    )

    init {
        root.setBackgroundColor(theme.bg)
        inner.orientation = LinearLayout.VERTICAL
        inner.setPadding(theme.dp(20), theme.dp(16), theme.dp(20), theme.dp(104))
        root.addView(inner)

        // 顶栏：问候 + 刷新
        val headerRow = LinearLayout(main).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        greetingView = theme.label("你好", 24, theme.text, true)
        headerRow.addView(greetingView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val refreshBtn = FrameLayout(main).apply {
            background = theme.circle(theme.surfaceSoft)
            setOnClickListener { main.refresh(true) }
        }
        refreshBtn.addView(theme.icon(R.drawable.ic_refresh, theme.muted, 18), FrameLayout.LayoutParams(theme.dp(18), theme.dp(18), Gravity.CENTER))
        headerRow.addView(refreshBtn, LinearLayout.LayoutParams(theme.dp(40), theme.dp(40)))
        inner.addView(headerRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, 0, theme.dp(12)) })

        // 连接状态胶囊
        statusPill = TextView(main).apply {
            textSize = 12f
            setPadding(theme.dp(12), theme.dp(6), theme.dp(12), theme.dp(6))
            background = theme.rounded(theme.surfaceSoft, 20f)
        }
        inner.addView(statusPill, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, 0, theme.dp(10)) })

        // 天气行
        weatherRow = LinearLayout(main).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        weatherRow.addView(theme.icon(R.drawable.ic_weather, theme.accent, 16), LinearLayout.LayoutParams(theme.dp(16), theme.dp(16)))
        weatherLabel = theme.label("", 12, theme.muted)
        weatherRow.addView(weatherLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(theme.dp(6), 0, 0, 0) })
        inner.addView(weatherRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, 0, theme.dp(12)) })

        // 语音入口
        val voicePill = LinearLayout(main).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(theme.dp(16), theme.dp(12), theme.dp(16), theme.dp(12))
            background = theme.rounded(theme.accentSoft, 16f)
            setOnClickListener { main.showVoice(true) }
        }
        voicePill.addView(theme.icon(R.drawable.ic_mic, theme.accent, 20), LinearLayout.LayoutParams(theme.dp(20), theme.dp(20)))
        voicePill.addView(
            theme.label("语音控制 · 试试「打开客厅灯」", 13, theme.accent, true),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(theme.dp(10), 0, 0, 0) }
        )
        inner.addView(voicePill, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, 0, theme.dp(12)) })

        // 离线横幅
        banner = TextView(main).apply {
            textSize = 12f
            setPadding(theme.dp(14), theme.dp(10), theme.dp(14), theme.dp(10))
            background = theme.rounded(theme.warnSoft, 12f)
            setTextColor(theme.warn)
            visibility = View.GONE
        }
        inner.addView(banner, theme.margin(0, 0, 0, 12))

        // 未连接引导卡
        onboarding = theme.card().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(theme.dp(24), theme.dp(28), theme.dp(24), theme.dp(24))
            visibility = View.GONE
        }
        onboarding.addView(
            theme.icon(R.drawable.ic_home, theme.accent, 44),
            LinearLayout.LayoutParams(theme.dp(44), theme.dp(44)).apply { gravity = Gravity.CENTER_HORIZONTAL; setMargins(0, 0, 0, theme.dp(12)) }
        )
        onboarding.addView(
            theme.label("连接你的 Home Assistant", 17, theme.text, true),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL; setMargins(0, 0, 0, theme.dp(8)) }
        )
        onboarding.addView(
            theme.label("填入 HA 地址和长期访问令牌后，首页就会出现家里的设备磁贴；断网时也能查看最近一次缓存。", 12, theme.muted).apply {
                gravity = Gravity.CENTER
            },
            theme.margin(0, 0, 0, 4)
        )
        val goBtn = theme.button("去连接", true)
        goBtn.setOnClickListener { main.switchTab(3) }
        onboarding.addView(
            goBtn,
            LinearLayout.LayoutParams(theme.dp(160), theme.dp(42)).apply { gravity = Gravity.CENTER_HORIZONTAL; setMargins(0, theme.dp(14), 0, 0) }
        )
        inner.addView(onboarding, theme.margin(0, 0, 0, 12))

        // 场景快捷
        sceneSection = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        sceneSection.addView(theme.label("场景", 15, theme.text, true), theme.margin(0, 0, 0, 8))
        val sceneScroll = HorizontalScrollView(main).apply { isHorizontalScrollBarEnabled = false }
        sceneRowInner = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL }
        sceneScroll.addView(sceneRowInner)
        sceneSection.addView(sceneScroll)
        inner.addView(sceneSection, theme.margin(0, 0, 0, 10))

        // 快捷指令（组合动作，本机定义，可发到桌面）
        quickSection = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val quickHead = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        quickHead.addView(theme.label("快捷指令", 15, theme.text, true))
        quickHead.addView(
            theme.label("＋", 15, theme.accent, true).apply {
                setPadding(theme.dp(12), theme.dp(4), theme.dp(12), theme.dp(4))
                setOnClickListener { main.openQuickEditor(null) }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        quickHead.addView(
            theme.label("管理", 13, theme.accent, true).apply {
                setPadding(theme.dp(8), theme.dp(4), theme.dp(0), theme.dp(4))
                setOnClickListener { main.openQuickEditor(null) }
            }
        )
        quickSection.addView(quickHead, theme.margin(0, 0, 0, 8))
        val quickScroll = HorizontalScrollView(main).apply { isHorizontalScrollBarEnabled = false }
        quickRowInner = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL }
        quickScroll.addView(quickRowInner)
        quickSection.addView(quickScroll)
        inner.addView(quickSection, theme.margin(0, 0, 0, 10))

        // 房间卡片
        roomSection = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        roomSection.addView(theme.label("房间", 15, theme.text, true), theme.margin(0, 0, 0, 8))
        val roomScroll = HorizontalScrollView(main).apply { isHorizontalScrollBarEnabled = false }
        roomRowInner = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL }
        roomScroll.addView(roomRowInner)
        roomSection.addView(roomScroll)
        inner.addView(roomSection, theme.margin(0, 0, 0, 4))

        // 常用设备
        favSection = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        favSection.addView(theme.label("常用", 15, theme.text, true), theme.margin(0, 4, 0, 8))
        favGrid = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL }
        favSection.addView(favGrid)
        inner.addView(favSection, theme.margin(0, 0, 0, 2))

        // 按房间分区的设备磁贴
        roomGrid = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL }
        inner.addView(roomGrid)
    }

    fun update(entities: List<Entity>, areas: Map<String, String>, weather: Entity?, status: MainActivity.Status, statusExtra: String) {
        val args = Args(entities, areas, weather, status, statusExtra)
        lastArgs = args
        if (!suppressed) render(args)
    }

    private fun render(args: Args) {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        greetingView.text = when {
            hour in 5..9 -> "早上好"
            hour in 10..12 -> "上午好"
            hour in 13..17 -> "下午好"
            else -> "晚上好"
        }
        statusPill.text = "● " + main.statusText()
        statusPill.setTextColor(
            when (args.status) {
                MainActivity.Status.ONLINE -> theme.ok
                MainActivity.Status.OFFLINE_CACHE, MainActivity.Status.CONNECTING -> theme.warn
                MainActivity.Status.ERROR -> theme.danger
                MainActivity.Status.DISCONNECTED -> theme.muted
            }
        )

        val wx = args.weather
        if (wx != null && wx.state !in setOf("unavailable", "unknown")) {
            val temp = wx.attrs.optDouble("temperature", Double.NaN)
            val humidity = wx.attrs.optDouble("humidity", Double.NaN)
            var line = ""
            if (!temp.isNaN()) line += Entity.formatTemp(temp) + "° "
            line += Entity.weatherLabel(wx.state)
            if (!humidity.isNaN()) line += " · 湿度 ${Entity.formatTemp(humidity)}%"
            weatherLabel.text = line
            weatherRow.visibility = View.VISIBLE
        } else {
            weatherRow.visibility = View.GONE
        }

        when {
            args.status == MainActivity.Status.OFFLINE_CACHE && args.entities.isNotEmpty() -> {
                banner.text = "离线中 · 显示 ${args.statusExtra} 的缓存，重连后自动同步"
                banner.visibility = View.VISIBLE
            }
            args.status == MainActivity.Status.ERROR && args.entities.isNotEmpty() -> {
                banner.text = "连接失败 · 暂时显示最近一次缓存"
                banner.visibility = View.VISIBLE
            }
            else -> banner.visibility = View.GONE
        }

        // 快捷指令：本机定义、不依赖连接，任何时候都显示（有指令才显示）
        val cmds = main.quickCommands
        if (cmds.isNotEmpty()) {
            quickRowInner.removeAllViews()
            cmds.take(10).forEach { cmd ->
                quickRowInner.addView(quickChip(cmd), cardParams())
            }
            quickSection.visibility = View.VISIBLE
        } else {
            quickSection.visibility = View.GONE
        }

        onboarding.visibility =
            if (args.entities.isEmpty() && args.status in setOf(MainActivity.Status.DISCONNECTED, MainActivity.Status.ERROR)) View.VISIBLE
            else View.GONE

        if (args.entities.isEmpty()) {
            sceneSection.visibility = View.GONE
            roomSection.visibility = View.GONE
            val miFavs = main.miFavoriteDevices()
            if (miFavs.isNotEmpty()) {
                // HA 未连接但米家云设备已在常用里：只渲染米家磁贴
                val structure = "mi|" + miFavs.joinToString(",") { "${it.did}:${main.miPowerOn(it)}:${it.isOnline}" }
                if (structure != lastStructure) {
                    lastStructure = structure
                    tiles.clear()
                    miTiles.clear()
                    favGrid.removeAllViews()
                    fillMiGrid(favGrid, miFavs)
                } else {
                    miFavs.forEach { miTiles[it.did]?.refresh(it) }
                }
                favSection.visibility = View.VISIBLE
            } else {
                favSection.visibility = View.GONE
                if (lastStructure.isNotEmpty()) {
                    lastStructure = ""
                    tiles.clear()
                    miTiles.clear()
                    favGrid.removeAllViews()
                    roomGrid.removeAllViews()
                    roomGrid.addView(theme.label("连接 Home Assistant 或登录小米账号后，设备会出现在这里。", 13, theme.muted), theme.margin(4, 8, 4, 8))
                }
            }
            return
        }

        val devices = args.entities.filter { it.isDevice }
        val sceneLikes = args.entities.filter { it.domain == "scene" || it.domain == "script" }
        val favorites = devices.filter { main.isFavorite(it.id) }
        val miFavs = main.miFavoriteDevices()
        val roomOf: (Entity) -> String = { e -> roomLabel(e, args.areas) }
        val others = devices.filter { !main.isFavorite(it.id) }
        val roomGroups = linkedMapOf<String, MutableList<Entity>>()
        others.sortedWith(
            compareBy(
                { roomOf(it) == "未分配" },
                { roomOf(it) },
                { Entity.DOMAIN_ORDER.indexOf(it.domain).let { i -> if (i < 0) 99 else i } },
                { it.name }
            )
        ).forEach { roomGroups.getOrPut(roomOf(it)) { mutableListOf() }.add(it) }

        // 场景快捷（每次重建，量小）
        if (sceneLikes.isNotEmpty()) {
            sceneRowInner.removeAllViews()
            sceneLikes.take(12).forEach { e ->
                sceneRowInner.addView(sceneChip(e), chipParams())
            }
            sceneSection.visibility = View.VISIBLE
        } else {
            sceneSection.visibility = View.GONE
        }

        // 房间卡片（每次重建，量小）
        if (devices.isNotEmpty()) {
            roomRowInner.removeAllViews()
            devices.groupBy { roomOf(it) }
                .map { (room, list) -> Triple(room, list.size, list.count { it.active }) }
                .sortedWith(compareBy({ it.first == "未分配" }, { it.first }))
                .forEach { (room, total, activeCount) ->
                    roomRowInner.addView(roomCard(room, total, activeCount), cardParams())
                }
            roomSection.visibility = View.VISIBLE
        } else {
            roomSection.visibility = View.GONE
        }

        // 磁贴：结构变化才重建，否则原地刷新
        val structure = args.entities.joinToString("|") { "${it.id}:${it.active}:${lightSliderSupported(it)}" } +
            "#" + args.areas.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" } +
            "#" + favorites.joinToString(",") { it.id } +
            "#" + miFavs.joinToString(",") { "${it.did}:${main.miPowerOn(it)}:${it.isOnline}" }
        if (structure != lastStructure) {
            lastStructure = structure
            tiles.clear()
            miTiles.clear()
            favGrid.removeAllViews()
            roomGrid.removeAllViews()
            if (favorites.isNotEmpty() || miFavs.isNotEmpty()) {
                favSection.visibility = View.VISIBLE
                if (favorites.isNotEmpty()) fillGrid(favGrid, favorites)
                if (miFavs.isNotEmpty()) fillMiGrid(favGrid, miFavs)
            } else {
                favSection.visibility = View.GONE
            }
            if (roomGroups.isEmpty()) {
                roomGrid.addView(theme.label("没有找到可控实体，请检查 Home Assistant 接入。", 13, theme.muted), theme.margin(4, 8, 4, 8))
            } else {
                roomGroups.forEach { (room, list) ->
                    roomGrid.addView(theme.label(room, 15, theme.text, true), theme.margin(0, 10, 0, 8))
                    fillGrid(roomGrid, list)
                }
            }
        } else {
            tiles.forEach { (id, tile) ->
                args.entities.firstOrNull { it.id == id }?.let { tile.refresh(it) }
            }
            miFavs.forEach { miTiles[it.did]?.refresh(it) }
        }
    }

    private fun roomLabel(e: Entity, areas: Map<String, String>): String =
        areas[e.id]?.takeIf { it.isNotBlank() } ?: "未分配"

    private fun lightSliderSupported(e: Entity): Boolean =
        e.domain == "light" && e.active &&
            ((e.attrs.optInt("supported_features", 0) and 1 != 0) || e.attrs.has("brightness"))

    private fun fillGrid(grid: LinearLayout, list: List<Entity>) {
        list.chunked(2).forEach { pair ->
            val row = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(tileFor(pair[0]).box, tileParams(true))
            if (pair.size == 2) row.addView(tileFor(pair[1]).box, tileParams(false))
            else row.addView(View(main), LinearLayout.LayoutParams(0, 0, 1f))
            grid.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, 0, theme.dp(10)) })
        }
    }

    private fun tileFor(e: Entity): Tile = tiles.getOrPut(e.id) { Tile().also { it.bind(e) } }

    // ---------- 米家云磁贴 ----------

    private fun fillMiGrid(grid: LinearLayout, list: List<MiDevice>) {
        list.chunked(2).forEach { pair ->
            val row = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(miTileFor(pair[0]).box, tileParams(true))
            if (pair.size == 2) row.addView(miTileFor(pair[1]).box, tileParams(false))
            else row.addView(View(main), LinearLayout.LayoutParams(0, 0, 1f))
            grid.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, 0, theme.dp(10)) })
        }
    }

    private fun miTileFor(d: MiDevice): MiTile = miTiles.getOrPut(d.did) { MiTile().also { it.bind(d) } }

    private inner class MiTile {
        val box = LinearLayout(main)

        private val iconFrame: FrameLayout
        private val iconView: ImageView
        private val nameView: TextView
        private val statusView: TextView
        private var current: MiDevice? = null

        init {
            box.orientation = LinearLayout.VERTICAL
            box.setPadding(theme.dp(14), theme.dp(12), theme.dp(14), theme.dp(12))
            val head = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            iconFrame = FrameLayout(main)
            iconView = theme.icon(R.drawable.ic_devices, theme.muted, 20)
            iconFrame.addView(iconView, FrameLayout.LayoutParams(theme.dp(20), theme.dp(20), Gravity.CENTER))
            head.addView(iconFrame, LinearLayout.LayoutParams(theme.dp(38), theme.dp(38)))
            nameView = theme.label("", 14, theme.text, true).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            }
            head.addView(nameView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(theme.dp(10), 0, 0, 0) })
            box.addView(head)
            statusView = theme.label("", 11, theme.muted).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            }
            box.addView(statusView, theme.margin(48, 4, 0, 0))
            box.setOnClickListener { current?.let { main.miToggle(it) } }
            box.setOnLongClickListener {
                current?.let { main.showMiMenu(box, it) }
                true
            }
        }

        fun bind(d: MiDevice) {
            current = d
            apply(d)
        }

        fun refresh(d: MiDevice) {
            current = d
            apply(d)
        }

        private fun apply(d: MiDevice) {
            val active = d.isOnline && main.miPowerOn(d)
            box.background = theme.rounded(if (active) theme.tileOn else theme.tileOff, 20f)
            iconFrame.background = theme.circle(theme.iconBg(active))
            iconView.setImageResource(MiSpecRepo.miIcon(d.model, d.urn))
            iconView.setColorFilter(theme.iconTint(active))
            nameView.text = d.name
            statusView.text = when {
                !d.isOnline -> "离线"
                active -> "已开启"
                else -> "已关闭"
            }
            statusView.setTextColor(if (active) theme.accent else theme.muted)
        }
    }

    private fun tileParams(first: Boolean) = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
        setMargins(0, 0, if (first) theme.dp(10) else 0, 0)
    }

    private fun chipParams() = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        setMargins(0, 0, theme.dp(8), 0)
    }

    private fun cardParams() = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT).apply {
        setMargins(0, 0, theme.dp(10), 0)
    }

    private fun sceneChip(e: Entity): LinearLayout = LinearLayout(main).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(theme.dp(14), theme.dp(8), theme.dp(14), theme.dp(8))
        background = theme.cardBg()
        setOnClickListener { main.toggle(e) }
        addView(theme.icon(theme.iconRes(e.domain), theme.accent, 16), LinearLayout.LayoutParams(theme.dp(16), theme.dp(16)))
        addView(
            theme.label(e.name, 12, theme.text),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(theme.dp(6), 0, 0, 0) }
        )
    }

    /** 快捷指令卡：点击整条执行，长按进编辑器 */
    private fun quickChip(cmd: QuickCommand): LinearLayout = LinearLayout(main).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(theme.dp(14), theme.dp(12), theme.dp(14), theme.dp(12))
        background = theme.rounded(theme.tileOn, 16f)
        setOnClickListener { main.runQuickCommand(cmd) }
        setOnLongClickListener {
            main.openQuickEditor(cmd)
            true
        }
        addView(
            theme.icon(R.drawable.ic_bolt, theme.iconTint(true), 18),
            LinearLayout.LayoutParams(theme.dp(18), theme.dp(18))
        )
        addView(
            theme.label(cmd.name, 13, theme.text, true).apply { setSingleLine(true) },
            theme.margin(0, 6, 0, 0)
        )
        addView(
            theme.label(cmd.summary(), 10, theme.muted).apply {
                setSingleLine(false)
                maxLines = 2
            },
            theme.margin(0, 2, 0, 0)
        )
    }

    private fun roomCard(room: String, total: Int, activeCount: Int): LinearLayout = LinearLayout(main).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(theme.dp(14), theme.dp(12), theme.dp(14), theme.dp(12))
        background = theme.cardBg()
        addView(theme.label(room, 14, theme.text, true))
        addView(theme.label("$total 台设备", 11, theme.muted), theme.margin(0, 3, 0, 0))
        addView(
            theme.label(if (activeCount > 0) "$activeCount 个开启" else "全部已关", 11, if (activeCount > 0) theme.accent else theme.muted),
            theme.margin(0, 2, 0, 0)
        )
        setOnClickListener {
            main.devices.setAreaFilter(room)
            main.switchTab(1)
        }
    }

    // ---------- 磁贴 ----------

    private inner class Tile {
        val box = LinearLayout(main)

        private val iconFrame: FrameLayout
        private val iconView: ImageView
        private val nameView: TextView
        private val statusView: TextView
        private val controlHolder = LinearLayout(main)
        private var seek: SeekBar? = null
        private var seekLabel: TextView? = null
        private var tempView: TextView? = null
        private var lastKind = "none"
        private var current = Entity("unknown.unknown", "unknown", "未知", "unknown", JSONObject())

        init {
            box.orientation = LinearLayout.VERTICAL
            box.setPadding(theme.dp(14), theme.dp(12), theme.dp(14), theme.dp(12))
            val head = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            iconFrame = FrameLayout(main)
            iconView = theme.icon(R.drawable.ic_home, theme.muted, 20)
            iconFrame.addView(iconView, FrameLayout.LayoutParams(theme.dp(20), theme.dp(20), Gravity.CENTER))
            head.addView(iconFrame, LinearLayout.LayoutParams(theme.dp(38), theme.dp(38)))
            nameView = theme.label("", 14, theme.text, true).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            }
            head.addView(nameView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(theme.dp(10), 0, 0, 0) })
            box.addView(head)
            statusView = theme.label("", 11, theme.muted).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            }
            box.addView(statusView, theme.margin(48, 4, 0, 0))
            box.addView(controlHolder, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, theme.dp(8), 0, 0) })
            box.setOnClickListener { main.toggle(current) }
            box.setOnLongClickListener {
                main.showEntityMenu(box, current)
                true
            }
        }

        fun bind(e: Entity) {
            current = e
            applyLook(e)
            nameView.text = e.name
            statusView.text = e.stateSummary()
            rebuildControl(e)
        }

        fun refresh(e: Entity) {
            current = e
            applyLook(e)
            nameView.text = e.name
            statusView.text = e.stateSummary()
            val kind = controlKind(e)
            if (kind != lastKind) rebuildControl(e) else updateControl(e)
        }

        private fun applyLook(e: Entity) {
            box.background = theme.rounded(if (e.active) theme.tileOn else theme.tileOff, 20f)
            iconFrame.background = theme.circle(theme.iconBg(e.active))
            iconView.setImageResource(theme.iconRes(e.domain))
            iconView.setColorFilter(theme.iconTint(e.active))
            statusView.setTextColor(if (e.active) theme.accent else theme.muted)
        }

        private fun controlKind(e: Entity): String = when {
            lightSliderSupported(e) -> "light"
            e.domain == "climate" && e.active -> "climate"
            else -> "none"
        }

        private fun rebuildControl(e: Entity) {
            lastKind = controlKind(e)
            controlHolder.removeAllViews()
            seek = null
            seekLabel = null
            tempView = null
            when (lastKind) {
                "light" -> {
                    val row = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                    val shown = theme.label("${e.attrs.optInt("brightness", 255) * 100 / 255}%", 11, theme.muted)
                    val bar = SeekBar(main).apply {
                        max = 255
                        progress = e.attrs.optInt("brightness", 255)
                        progressTintList = ColorStateList.valueOf(theme.accent)
                        thumbTintList = ColorStateList.valueOf(theme.accent)
                    }
                    bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                            shown.text = "${value * 100 / 255}%"
                        }

                        override fun onStartTrackingTouch(bar: SeekBar?) {
                            suppressed = true
                        }

                        override fun onStopTrackingTouch(bar: SeekBar?) {
                            suppressed = false
                            val value = bar?.progress ?: return
                            if (value == 0) main.toggle(current)
                            else main.callService(
                                "light", "turn_on",
                                JSONObject().put("entity_id", current.id).put("brightness", value),
                                "亮度 ${value * 100 / 255}%"
                            )
                        }
                    })
                    row.addView(bar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    row.addView(shown, LinearLayout.LayoutParams(theme.dp(38), LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(theme.dp(4), 0, 0, 0) })
                    controlHolder.addView(row)
                    seek = bar
                    seekLabel = shown
                }
                "climate" -> {
                    val row = climateRow(e)
                    controlHolder.addView(row)
                }
            }
        }

        private fun climateRow(e: Entity): LinearLayout {
            val step = e.attrs.optDouble("target_temp_step", 1.0).takeIf { it > 0 } ?: 1.0
            val minT = e.attrs.optDouble("min_temp", 16.0)
            val maxT = e.attrs.optDouble("max_temp", 30.0)
            var target = e.attrs.optDouble("temperature", Double.NaN).takeIf { !it.isNaN() }
                ?: e.attrs.optDouble("current_temperature", 24.0)
            val row = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val shown = theme.label("${Entity.formatTemp(target)}°", 15, theme.text, true)
            fun adjust(up: Boolean) {
                val next = (target + if (up) step else -step).coerceIn(minT, maxT)
                target = next
                shown.text = "${Entity.formatTemp(next)}°"
                main.callService(
                    "climate", "set_temperature",
                    JSONObject().put("entity_id", current.id).put("temperature", next),
                    "目标 ${Entity.formatTemp(next)}°C"
                )
            }
            val minus = theme.button("−", false)
            minus.setOnClickListener { adjust(false) }
            val plus = theme.button("+", false)
            plus.setOnClickListener { adjust(true) }
            row.addView(minus, LinearLayout.LayoutParams(theme.dp(40), theme.dp(36)))
            row.addView(shown, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { gravity = Gravity.CENTER })
            row.addView(plus, LinearLayout.LayoutParams(theme.dp(40), theme.dp(36)))
            tempView = shown
            return row
        }

        private fun updateControl(e: Entity) {
            when (lastKind) {
                "light" -> {
                    val bar = seek ?: return
                    if (!bar.isPressed) {
                        bar.progress = e.attrs.optInt("brightness", 255)
                        seekLabel?.text = "${bar.progress * 100 / 255}%"
                    }
                }
                "climate" -> {
                    val t = e.attrs.optDouble("temperature", Double.NaN)
                    if (!t.isNaN()) tempView?.text = "${Entity.formatTemp(t)}°"
                }
            }
        }
    }
}
