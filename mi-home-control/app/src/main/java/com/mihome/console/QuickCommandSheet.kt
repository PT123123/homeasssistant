package com.mihome.console

import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject

/**
 * 快捷指令编辑器（底部浮层）。
 * 编辑名称 + 动作序列（从可控实体添加 开/关/温度 动作），并提供回家/离家/晚安/起床模板。
 * 保存后回写 main.saveQuickCommand，首页与桌面快捷方式即时刷新。
 */
class QuickCommandSheet(private val main: MainActivity, private val theme: Theme) {

    val root = FrameLayout(main).apply { visibility = View.GONE }
    var isOpen = false
        private set

    private val card = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL }
    private val nameInput: EditText = theme.input("指令名称，如「回家」", false)
    private val actionList: LinearLayout = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL }
    private val templateRow: LinearLayout = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL }
    private val pickerBox: LinearLayout = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
    private val pickerList: LinearLayout = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL }
    private val emptyHint: TextView = theme.label("还没有可控设备。先在「我的」页连接 Home Assistant，再回来添加动作。", 12, theme.muted)

    private var editing: QuickCommand? = null
    private val actions = mutableListOf<QuickAction>()

    private val PICKER_DOMAINS = setOf(
        "light", "switch", "climate", "cover", "fan", "input_boolean",
        "scene", "script", "button", "media_player", "vacuum", "lock"
    )

    init {
        val dim = View(main)
        dim.setBackgroundColor(theme.dim)
        dim.setOnClickListener { close() }
        root.addView(dim, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        card.orientation = LinearLayout.VERTICAL
        card.setPadding(theme.dp(20), theme.dp(18), theme.dp(20), theme.dp(26))
        card.background = theme.rounded(theme.surface, 22f)
        root.addView(card, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        val titleRow = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        titleRow.addView(theme.label("快捷指令", 17, theme.text, true))
        titleRow.addView(
            theme.label("管理", 13, theme.accent, true).apply {
                setPadding(theme.dp(12), theme.dp(4), theme.dp(0), theme.dp(4))
                setOnClickListener { if (editing != null) { editing = null; rebuild() } }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        titleRow.addView(
            theme.icon(R.drawable.ic_close, theme.muted, 20).apply { setOnClickListener { close() } },
            LinearLayout.LayoutParams(theme.dp(22), theme.dp(22))
        )
        card.addView(titleRow, theme.margin(0, 0, 0, 12))

        card.addView(theme.label("名称", 12, theme.muted), theme.margin(0, 0, 0, 4))
        nameInput.background = theme.rounded(theme.field, 12f)
        card.addView(nameInput, theme.margin(0, 0, 0, 14))

        card.addView(theme.label("动作序列", 12, theme.muted), theme.margin(0, 0, 0, 4))
        card.addView(actionList)
        card.addView(theme.label("点击运行时按顺序依次执行。", 11, theme.muted), theme.margin(0, 6, 0, 0))

        templateRow.gravity = Gravity.CENTER_VERTICAL
        rebuildTemplateRow()
        card.addView(theme.label("从模板创建", 12, theme.muted), theme.margin(0, 14, 0, 4))
        card.addView(templateRow, theme.margin(0, 0, 0, 4))

        card.addView(theme.button("＋ 添加动作", true).apply {
            setOnClickListener { openPicker() }
        }, theme.margin(0, 14, 0, 0))

        // 实体选择器（收起状态）
        pickerBox.addView(theme.label("选择设备 / 场景", 12, theme.muted), theme.margin(0, 2, 0, 6))
        val scroll = ScrollView(main).apply { isVerticalScrollBarEnabled = false }
        scroll.addView(pickerList)
        pickerBox.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, theme.dp(240)))
        card.addView(pickerBox, theme.margin(0, 10, 0, 0))

        val save = theme.button("保存快捷指令", true)
        save.setOnClickListener { save() }
        card.addView(save, theme.margin(0, 16, 0, 0))
    }

    fun open(cmd: QuickCommand?) {
        editing = cmd
        actions.clear()
        cmd?.actions?.let { actions.addAll(it) }
        nameInput.setText(cmd?.name ?: "")
        pickerBox.visibility = View.GONE
        isOpen = true
        root.visibility = View.VISIBLE
        rebuild()
    }

    fun close() {
        isOpen = false
        root.visibility = View.GONE
    }

    private fun rebuild() {
        nameInput.visibility = if (editing == null) View.GONE else View.VISIBLE
        // 编辑态显示动作列表；新建态显示模板 + 说明
        actionList.visibility = if (editing == null) View.GONE else View.VISIBLE
        templateRow.visibility = View.VISIBLE
        actionList.removeAllViews()
        if (editing == null) {
            actionList.addView(
                theme.label("先选一个模板，或直接「添加动作」从零创建。", 12, theme.muted),
                theme.margin(0, 0, 0, 4)
            )
        } else {
            if (actions.isEmpty()) {
                actionList.addView(theme.label("还没有动作，点下面「添加动作」。", 12, theme.muted), theme.margin(0, 0, 0, 4))
            }
            actions.forEachIndexed { i, a ->
                actionList.addView(actionRow(i, a), theme.margin(0, 0, 0, 8))
            }
            rebuildTemplateRow()
        }
        rebuildPicker()
    }

    private fun actionRow(index: Int, a: QuickAction): LinearLayout = LinearLayout(main).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(theme.dp(12), theme.dp(10), theme.dp(12), theme.dp(10))
        background = theme.rounded(theme.field, 12f)
        addView(
            theme.iconCircle(theme.iconRes(a.domain), theme.iconTint(true), theme.iconBg(true), 34, 18),
            LinearLayout.LayoutParams(theme.dp(34), theme.dp(34))
        )
        val col = LinearLayout(main).apply { orientation = LinearLayout.VERTICAL }
        val verb = when {
            a.domain in setOf("scene", "script") -> "运行"
            a.service == "turn_on" -> "开"
            a.service == "turn_off" -> "关"
            a.service == "press" -> "按下"
            a.service == "set_temperature" -> "设定"
            a.service == "start" -> "启动"
            a.service == "return_to_base" -> "回充"
            else -> a.service
        }
        val temp = a.data?.optDouble("temperature", -1.0)?.takeIf { it > 0 }?.let { " ${it.toInt()}°" } ?: ""
        col.addView(theme.label("$verb ${QuickAction.shortName(a.entityId)}$temp", 13, theme.text, true))
        col.addView(theme.label("${a.domain}.${a.service}", 10, theme.muted), theme.margin(0, 2, 0, 0))
        addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(theme.dp(10), 0, theme.dp(8), 0) })
        addView(
            theme.label("删", 12, theme.danger, true).apply {
                setPadding(theme.dp(10), theme.dp(6), theme.dp(6), theme.dp(6))
                setOnClickListener {
                    actions.removeAt(index)
                    rebuild()
                }
            }
        )
    }

    private fun rebuildTemplateRow() {
        templateRow.removeAllViews()
        val names = listOf("回家", "离家", "晚安", "起床")
        names.forEach { n ->
            templateRow.addView(
                theme.button(n, false).apply { setOnClickListener { applyTemplate(n) } },
                LinearLayout.LayoutParams(0, theme.dp(40), 1f).apply { setMargins(theme.dp(3), 0, theme.dp(3), 0) }
            )
        }
    }

    private fun rebuildPicker() {
        pickerList.removeAllViews()
        val list = main.entities.filter { it.domain in PICKER_DOMAINS && it.state != "unavailable" }
        if (list.isEmpty()) {
            pickerList.addView(emptyHint)
            return
        }
        list.forEach { e ->
            pickerList.addView(pickerRow(e), theme.margin(0, 0, 0, 6))
        }
    }

    private fun pickerRow(e: Entity): LinearLayout = LinearLayout(main).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8))
        background = theme.rounded(theme.field, 12f)
        addView(
            theme.iconCircle(theme.iconRes(e.domain), theme.iconTint(e.active), theme.iconBg(e.active), 32, 17),
            LinearLayout.LayoutParams(theme.dp(32), theme.dp(32))
        )
        addView(
            theme.label(e.name, 13, theme.text, true).apply { setSingleLine(true) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(theme.dp(10), 0, 0, 0) }
        )
        when (e.domain) {
            "scene", "script", "button" -> addView(
                miniBtn(if (e.domain == "button") "按下" else "运行") {
                    addAction(QuickAction(e.domain, if (e.domain == "button") "press" else "turn_on", e.id))
                }
            )
            "climate" -> {
                addView(miniBtn("开") { addAction(QuickAction("climate", "turn_on", e.id)) })
                addView(miniBtn("关") { addAction(QuickAction("climate", "turn_off", e.id)) })
                addView(miniBtn("26°") {
                    addAction(
                        QuickAction("climate", "set_temperature", e.id, JSONObject().put("temperature", 26))
                    )
                })
            }
            "vacuum" -> addView(miniBtn("启动") { addAction(QuickAction("vacuum", "start", e.id)) })
            "media_player" -> {
                addView(miniBtn("播放") { addAction(QuickAction("media_player", "media_play", e.id)) })
                addView(miniBtn("暂停") { addAction(QuickAction("media_player", "media_pause", e.id)) })
            }
            else -> {
                addView(miniBtn("开") { addAction(QuickAction(e.domain, "turn_on", e.id)) })
                addView(miniBtn("关") { addAction(QuickAction(e.domain, "turn_off", e.id)) })
            }
        }
    }

    private fun miniBtn(text: String, onClick: () -> Unit): TextView =
        theme.label(text, 12, theme.accent, true).apply {
            setPadding(theme.dp(10), theme.dp(6), theme.dp(10), theme.dp(6))
            background = theme.rounded(theme.accentSoft, 10f)
            setOnClickListener { onClick() }
        }

    private fun addAction(a: QuickAction) {
        if (editing == null) editing = QuickCommand(nextId(), "", emptyList())
        actions.add(a)
        pickerBox.visibility = View.GONE
        rebuild()
    }

    private fun openPicker() {
        if (editing == null) editing = QuickCommand(nextId(), "", emptyList())
        pickerBox.visibility = if (pickerBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        rebuildPicker()
    }

    private fun applyTemplate(name: String) {
        editing = QuickCommand(nextId(), name, emptyList())
        actions.clear()
        val lights = main.entities.filter { it.domain == "light" }
        val covers = main.entities.filter { it.domain == "cover" }
        val climates = main.entities.filter { it.domain == "climate" }
        val switches = main.entities.filter { it.domain in setOf("switch", "input_boolean") }
        fun firstLight(keywords: List<String>): Entity? =
            lights.firstOrNull { l -> keywords.any { l.name.contains(it) } } ?: lights.firstOrNull()
        when (name) {
            "回家" -> {
                firstLight(listOf("玄关", "门", "客厅"))?.let { actions.add(QuickAction("light", "turn_on", it.id)) }
                climates.firstOrNull()?.let { actions.add(QuickAction("climate", "set_temperature", it.id, JSONObject().put("temperature", 26))) }
                switches.firstOrNull { it.name.contains("回家") || it.name.contains("布防") }?.let { actions.add(QuickAction(it.domain, "turn_on", it.id)) }
            }
            "离家" -> {
                lights.forEach { actions.add(QuickAction("light", "turn_off", it.id)) }
                covers.forEach { actions.add(QuickAction("cover", "close_cover", it.id)) }
                climates.forEach { actions.add(QuickAction("climate", "turn_off", it.id)) }
            }
            "晚安" -> {
                lights.firstOrNull { it.name.contains("卧室") || it.name.contains("床头") }?.let { actions.add(QuickAction("light", "turn_on", it.id)) }
                lights.filter { !(it.name.contains("卧室") || it.name.contains("床头")) }.take(4).forEach { actions.add(QuickAction("light", "turn_off", it.id)) }
                covers.forEach { actions.add(QuickAction("cover", "close_cover", it.id)) }
            }
            "起床" -> {
                lights.firstOrNull { it.name.contains("卧室") || it.name.contains("床头") || it.name.contains("窗帘") }?.let { actions.add(QuickAction("light", "turn_on", it.id)) }
                covers.forEach { actions.add(QuickAction("cover", "open_cover", it.id)) }
            }
        }
        if (actions.isEmpty()) {
            main.toast("没有匹配的设备，模板是空的；用「添加动作」自己搭一个吧")
        }
        pickerBox.visibility = View.GONE
        rebuild()
    }

    private fun save() {
        val cmd = editing ?: return
        val name = nameInput.text.toString().trim().ifEmpty { cmd.name.ifEmpty { "指令" } }
        if (actions.isEmpty()) {
            main.toast("至少要有一个动作")
            return
        }
        val finalCmd = QuickCommand(id = cmd.id.ifEmpty { nextId() }, name = name, actions = actions.toList())
        main.saveQuickCommand(finalCmd)
        close()
    }

    private fun nextId(): String = "qc_${System.currentTimeMillis()}"
}
