package com.mihome.console

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 壳 Activity：edge-to-edge 系统栏适配、四 Tab 底栏导航、页面与浮层调度、
 * 双数据源轮询（Home Assistant + 小米云直连）与连接状态管理。
 * 所有页面通过它访问共享数据与控制通道。
 */
class MainActivity : Activity() {

    enum class Status { DISCONNECTED, CONNECTING, ONLINE, OFFLINE_CACHE, ERROR }

    lateinit var theme: Theme
        private set
    lateinit var store: Store
        private set
    lateinit var dashboard: PageDashboard
        private set
    lateinit var devices: PageDevices
        private set
    lateinit var scenes: PageScenes
        private set
    lateinit var mine: PageMine
        private set
    lateinit var voice: PageVoice
        private set
    lateinit var sheet: SheetDevice
        private set
    lateinit var miSheet: SheetMiDevice
        private set
    lateinit var miSpeakerSheet: SheetMiSpeaker
        private set
    lateinit var camera: PageCamera
        private set
    lateinit var quickSheet: QuickCommandSheet
        private set

    var quickCommands: List<QuickCommand> = emptyList()
        private set

    var entities: List<Entity> = emptyList()
        private set
    var areas: Map<String, String> = emptyMap()
        private set
    var weather: Entity? = null
        private set
    var status: Status = Status.DISCONNECTED
        private set
    var statusExtra: String = ""
        private set

    // ---------- 小米云直连状态 ----------

    var miClient: MiCloudClient? = null
        private set
    var miDevices: List<MiDevice> = emptyList()
        private set
    var miSpeakers: List<MiSpeaker> = emptyList()
        private set
    var miStatus: MiStatus = MiStatus.LOGGED_OUT
        private set
    var miStatusExtra: String = ""
        private set

    val worker = Executors.newSingleThreadExecutor()
    private val miWorker = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    private val miSpecs = ConcurrentHashMap<String, MiSpec>()
    private val miPropMap = ConcurrentHashMap<String, MutableMap<String, Any?>>()
    private val miOldMap = ConcurrentHashMap<String, MutableMap<String, Any?>>()
    private val miSpeakerStatusMap = ConcurrentHashMap<String, JSONObject>()
    private val miSpecFetching: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val miBusy = AtomicBoolean(false)
    private var pendingClient: MiCloudClient? = null
    private var miUser = ""
    private var miPass = ""
    private var miRegion = "cn"
    private var miRemember = false
    private var miLastDevicesLoad = 0L
    private var miPropCursor = 0
    private var miPollCount = 0
    private var miTick = 0

    private var baseUrl = ""
    private var token = ""
    private var loading = false
    private var justConnected = false
    private var pendingCommand: String? = null
    private var pendingQuick: String? = null
    private var saveTokenOnSuccess: Boolean? = null
    private var areasLoaded = false
    private var favorites: MutableSet<String> = mutableSetOf()

    private lateinit var content: FrameLayout
    private lateinit var tabs: LinearLayout
    private lateinit var tabItems: List<TabItem>
    private var currentTab = 0

    private data class TabItem(val item: FrameLayout, val icon: ImageView, val label: TextView)

    private val refreshLoop = object : Runnable {
        override fun run() {
            if (token.isNotBlank() && !loading) loadEntities(false)
            miTick++
            if (miStatus == MiStatus.ONLINE && miTick % 2 == 0) miPoll()
            handler.postDelayed(this, 7000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (File(filesDir, CrashActivity.FILE_NAME).exists()) {
            startActivity(Intent(this, CrashActivity::class.java))
            finish()
            return
        }
        theme = Theme(this)
        store = Store(this)
        baseUrl = store.loadUrl()
        favorites = store.loadFavorites()
        if (store.loadRemember()) token = store.loadTokenEnc() ?: ""

        content = FrameLayout(this).apply { setBackgroundColor(theme.bg) }
        setupEdgeToEdge()

        dashboard = PageDashboard(this, theme)
        devices = PageDevices(this, theme)
        scenes = PageScenes(this, theme)
        mine = PageMine(this, theme)
        voice = PageVoice(this, theme)
        sheet = SheetDevice(this, theme)
        miSheet = SheetMiDevice(this, theme)
        miSpeakerSheet = SheetMiSpeaker(this, theme)
        camera = PageCamera(this, theme)
        quickSheet = QuickCommandSheet(this, theme)
        quickCommands = store.loadQuickCommands()

        content.addView(dashboard.root, matchParent())
        content.addView(devices.root, matchParent())
        content.addView(scenes.root, matchParent())
        content.addView(mine.root, matchParent())
        content.addView(camera.root, matchParent())
        tabs = buildTabs()
        content.addView(tabs, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, theme.dp(64), Gravity.BOTTOM))
        content.addView(voice.root, matchParent())
        content.addView(sheet.root, matchParent())
        content.addView(miSheet.root, matchParent())
        content.addView(miSpeakerSheet.root, matchParent())
        content.addView(quickSheet.root, matchParent())
        setContentView(content)
        applyBarAppearance()

        switchTab(0)
        handler.postDelayed(refreshLoop, 7000)
        restoreMi()
        syncQuickShortcuts()
        if (intent?.getStringExtra("cmd") == null && intent?.getStringExtra("quick") == null) restoreLocalState()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** 摄像头页的「选择录像文件 / 选择录像目录」走 SAF，结果转发给 PageCamera。 */
    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (::camera.isInitialized) camera.onActivityResult(requestCode, resultCode, data)
    }

    // ---------- 系统栏（edge-to-edge）----------

    @Suppress("DEPRECATION")
    private fun setupEdgeToEdge() {
        window.setStatusBarColor(Color.TRANSPARENT)
        window.setNavigationBarColor(Color.TRANSPARENT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
        // 注意：这里不能碰 window.insetsController——DecorView 要到 setContentView 才存在，
        // Android 16 起 getInsetsController 不再判空会直接 NPE（见 crash log 2026-11-01）
        content.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val top = insets.getInsets(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
                val nav = insets.getInsets(WindowInsets.Type.navigationBars()).bottom
                val ime = insets.getInsets(WindowInsets.Type.ime())
                val imeVisible = insets.isVisible(WindowInsets.Type.ime())
                v.setPadding(0, top, 0, maxOf(nav, if (imeVisible) ime.bottom else 0))
                val consumed = WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout() or
                    WindowInsets.Type.navigationBars() or WindowInsets.Type.ime()
                WindowInsets.Builder(insets).setInsets(consumed, android.graphics.Insets.of(0, 0, 0, 0)).build()
            } else {
                @Suppress("DEPRECATION")
                val top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                val bottom = insets.systemWindowInsetBottom
                v.setPadding(0, top, 0, bottom)
                insets
            }
        }
    }

    /** 浅色主题 → 深色状态栏图标；深色主题 → 浅色图标 */
    @Suppress("DEPRECATION")
    private fun applyBarAppearance() {
        val lightIcons = theme.isDark
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { controller ->
                val statusFlag = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                val navFlag = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                controller.setSystemBarsAppearance(if (lightIcons) 0 else statusFlag, statusFlag)
                controller.setSystemBarsAppearance(if (lightIcons) 0 else navFlag, navFlag)
            }
        } else {
            @Suppress("DEPRECATION")
            var flags = window.decorView.systemUiVisibility
            flags = if (lightIcons) flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
            else flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            flags = if (lightIcons) flags and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            else flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = flags
        }
    }

    // ---------- 导航 ----------

    private fun buildTabs(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(theme.navBg)
            setPadding(theme.dp(10), theme.dp(6), theme.dp(10), theme.dp(6))
            elevation = theme.dpf(14f)
        }
        val defs = listOf(
            R.drawable.ic_home to "首页",
            R.drawable.ic_devices to "设备",
            R.drawable.ic_scene to "场景",
            R.drawable.ic_person to "我的",
            R.drawable.ic_camera to "摄像头"
        )
        val items = mutableListOf<TabItem>()
        defs.forEachIndexed { index, (iconRes, title) ->
            val item = FrameLayout(this)
            val column = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, theme.dp(5), 0, theme.dp(5))
            }
            val iconView = theme.icon(iconRes, theme.muted, 22)
            val labelView = theme.label(title, 10, theme.muted, true).apply { gravity = Gravity.CENTER }
            column.addView(iconView)
            column.addView(labelView)
            item.addView(column, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            item.setOnClickListener { switchTab(index) }
            bar.addView(item, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
            items.add(TabItem(item, iconView, labelView))
        }
        tabItems = items
        return bar
    }

    fun switchTab(index: Int) {
        currentTab = index
        val roots = listOf(dashboard.root, devices.root, scenes.root, mine.root, camera.root)
        roots.forEachIndexed { i, v -> v.visibility = if (i == index) View.VISIBLE else View.GONE }
        if (index == 4) camera.onShow()
        tabItems.forEachIndexed { i, tab ->
            val selected = i == index
            val column = tab.item.getChildAt(0)
            column.background = theme.rounded(if (selected) theme.accentSoft else Color.TRANSPARENT, 14f)
            tab.icon.setColorFilter(if (selected) theme.accent else theme.muted)
            tab.label.setTextColor(if (selected) theme.accent else theme.muted)
        }
    }

    // ---------- 状态与数据（HA）----------

    private fun restoreLocalState() {
        val cached = store.loadCache()
        if (token.isNotBlank() && baseUrl.startsWith("http")) {
            setStatus(Status.CONNECTING)
            loadEntities(true)
        } else if (cached != null && cached.entities.isNotEmpty()) {
            entities = cached.entities
            areas = cached.areas
            weather = cached.weather
            setStatus(Status.OFFLINE_CACHE, "${cached.timeLabel} 更新")
        } else {
            setStatus(Status.DISCONNECTED)
        }
        pushUpdate()
    }

    private fun setStatus(s: Status, extra: String = "") {
        status = s
        statusExtra = extra
    }

    fun statusText(): String {
        val ha = when (status) {
            Status.DISCONNECTED -> "未连接"
            Status.CONNECTING -> "正在连接…"
            Status.ONLINE -> "已连接 · ${entities.size} 个设备"
            Status.OFFLINE_CACHE -> "离线缓存 · $statusExtra"
            Status.ERROR -> "连接失败"
        }
        return when (miStatus) {
            MiStatus.ONLINE -> "$ha · 米家 ${miDevices.size} 台"
            MiStatus.ERROR -> "$ha · 米家异常"
            else -> ha
        }
    }

    fun isConnected(): Boolean = token.isNotBlank()

    private fun pushUpdate() {
        dashboard.update(entities, areas, weather, status, statusExtra)
        devices.update(entities, areas, miDevices, miSpeakers)
        scenes.update(entities)
        mine.refreshInfo()
    }

    fun refresh(manual: Boolean) = loadEntities(manual)

    private fun loadEntities(showLoading: Boolean) {
        if (loading || token.isBlank()) return
        loading = true
        if (showLoading && status != Status.OFFLINE_CACHE) setStatus(Status.CONNECTING)
        worker.execute {
            try {
                val all = HaClient(baseUrl, token).getStates().map { Entity.from(it) }
                val deviceList = all.filter { it.domain in Entity.SUPPORTED }
                val wx = all.firstOrNull { it.domain == "weather" }
                runOnUiThread {
                    saveTokenOnSuccess?.let { remember ->
                        store.saveRemember(remember)
                        if (remember && !store.saveTokenEnc(token)) store.saveRemember(false)
                        if (!remember) store.clearRemember()
                    }
                    saveTokenOnSuccess = null
                    entities = deviceList
                    weather = wx
                    store.saveCache(deviceList, areas, weather)
                    setStatus(Status.ONLINE, "${deviceList.size} 个设备")
                    if (justConnected) {
                        justConnected = false
                        switchTab(0)
                    }
                    if (!areasLoaded) fetchAreas()
                    pendingCommand?.let { pending ->
                        pendingCommand = null
                        if (pending == "语音") voice.startListening() else voice.runText(pending)
                    }
                    pendingQuick?.let { qid ->
                        pendingQuick = null
                        pendingQuickCommand(qid)?.let { runQuickCommand(it) }
                    }
                    loading = false
                    pushUpdate()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    loading = false
                    val cached = store.loadCache()
                    if (cached != null && cached.entities.isNotEmpty()) {
                        entities = cached.entities
                        areas = cached.areas
                        weather = cached.weather
                        setStatus(Status.OFFLINE_CACHE, "${cached.timeLabel} 更新")
                    } else {
                        setStatus(Status.ERROR, e.message ?: "请检查地址、令牌和网络")
                    }
                    pushUpdate()
                }
            }
        }
    }

    private fun fetchAreas() {
        worker.execute {
            val map = try {
                HaClient(baseUrl, token).getAreas()
            } catch (e: Exception) {
                emptyMap<String, String>()
            }
            runOnUiThread {
                if (map.isNotEmpty()) {
                    areas = map
                    areasLoaded = true
                    store.saveCache(entities, areas, weather)
                    pushUpdate()
                }
            }
        }
    }

    fun connect(url: String, tokenInput: String, remember: Boolean) {
        val trimmedUrl = url.trim().trimEnd('/')
        if (!trimmedUrl.startsWith("http://") && !trimmedUrl.startsWith("https://")) {
            mine.setStatus("地址请以 http:// 或 https:// 开头。")
            return
        }
        if (tokenInput.isBlank()) {
            mine.setStatus("请输入 Home Assistant 长期访问令牌。")
            return
        }
        baseUrl = trimmedUrl
        token = tokenInput
        store.saveUrl(baseUrl)
        saveTokenOnSuccess = remember
        justConnected = true
        areasLoaded = false
        setStatus(Status.CONNECTING)
        mine.setStatus("正在连接…")
        pushUpdate()
        loadEntities(true)
    }

    // ---------- 控制通道（Home Assistant）----------

    fun callService(domain: String, service: String, body: JSONObject, successMsg: String? = null, onDone: ((Boolean) -> Unit)? = null) {
        if (token.isBlank()) {
            Toast.makeText(this, "请先到「我的」页连接 Home Assistant", Toast.LENGTH_SHORT).show()
            onDone?.invoke(false)
            return
        }
        worker.execute {
            var ok = true
            var err = ""
            try {
                HaClient(baseUrl, token).callService(domain, service, body)
            } catch (e: Exception) {
                ok = false
                err = e.message ?: "网络错误"
            }
            runOnUiThread {
                if (ok) {
                    if (successMsg != null) Toast.makeText(this, successMsg, Toast.LENGTH_SHORT).show()
                    loadEntities(false)
                } else {
                    Toast.makeText(this, "控制失败：$err", Toast.LENGTH_SHORT).show()
                }
                onDone?.invoke(ok)
            }
        }
    }

    fun toggle(e: Entity) {
        val service = when (e.domain) {
            "scene", "script" -> "turn_on"
            "button" -> "press"
            "lock" -> if (e.state == "locked") "unlock" else "lock"
            "cover" -> if (e.state == "open") "close_cover" else "open_cover"
            "vacuum" -> if (e.state == "docked" || e.state == "idle" || e.state == "paused") "start" else "return_to_base"
            "climate" -> if (e.state in setOf("off", "unavailable", "unknown")) "turn_on" else "turn_off"
            "automation" -> if (e.state == "on") "turn_off" else "turn_on"
            else -> if (e.state in setOf("on", "playing", "open", "unlocked")) "turn_off" else "turn_on"
        }
        callService(e.domain, service, JSONObject().put("entity_id", e.id), "已发送「${e.name}」指令")
    }

    // ---------- 快捷指令 ----------

    fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /** 保存（新增或覆盖）快捷指令，并同步桌面快捷方式 */
    fun saveQuickCommand(cmd: QuickCommand) {
        val list = quickCommands.toMutableList()
        val at = list.indexOfFirst { it.id == cmd.id }
        if (at >= 0) list[at] = cmd else list.add(cmd)
        quickCommands = list
        store.saveQuickCommands(list)
        syncQuickShortcuts()
        pushUpdate()
        toast("已保存「${cmd.name}」")
    }

    fun deleteQuickCommand(id: String) {
        quickCommands = quickCommands.filterNot { it.id == id }
        store.saveQuickCommands(quickCommands)
        removeQuickShortcut(id)
        pushUpdate()
    }

    /** 顺序执行整条指令：单个 worker 任务里串行调用，结束统一提示 + 刷新 */
    fun runQuickCommand(cmd: QuickCommand) {
        if (token.isBlank()) {
            Toast.makeText(this, "请先到「我的」页连接 Home Assistant", Toast.LENGTH_SHORT).show()
            return
        }
        if (cmd.actions.isEmpty()) {
            toast("「${cmd.name}」没有动作")
            return
        }
        worker.execute {
            var okCount = 0
            val failed = StringBuilder()
            for (a in cmd.actions) {
                try {
                    val body = JSONObject().put("entity_id", a.entityId)
                    a.data?.let { data -> data.keys().forEach { k -> body.put(k, data.get(k)) } }
                    HaClient(baseUrl, token).callService(a.domain, a.service, body)
                    okCount++
                } catch (e: Exception) {
                    failed.append(QuickAction.shortName(a.entityId)).append(' ')
                }
            }
            runOnUiThread {
                val msg = if (failed.isEmpty()) "「${cmd.name}」已执行 $okCount 项"
                          else "「${cmd.name}」成功 $okCount 项，失败：${failed.trim()}"
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                loadEntities(false)
            }
        }
    }

    fun openQuickEditor(cmd: QuickCommand?) {
        quickSheet.open(cmd)
    }

    /** 把快捷指令同步成动态桌面快捷方式（长按应用图标可见） */
    private fun syncQuickShortcuts() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) return
        val manager = getSystemService(ShortcutManager::class.java)
        if (manager.isRateLimitingActive) return
        val existing = manager.dynamicShortcuts.map { it.id }.toSet()
        val wanted = quickCommands.take(4)
        val list = wanted.map { cmd ->
            ShortcutInfo.Builder(this, cmd.id)
                .setShortLabel(cmd.name.take(10))
                .setLongLabel("${cmd.name} · ${cmd.summary()}")
                .setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
                .setIntent(
                    Intent(this, MainActivity::class.java)
                        .setAction(Intent.ACTION_VIEW)
                        .putExtra("quick", cmd.id)
                )
                .build()
        }
        // 逐个增删，避免整体 setDynamicShortcuts 清掉语音快捷方式之外的东西
        val wantedIds = wanted.map { it.id }.toSet()
        val toRemove = (existing - wantedIds).toList()
        if (toRemove.isNotEmpty()) manager.removeDynamicShortcuts(toRemove)
        wanted.forEach { cmd ->
            val current = list.firstOrNull { it.id == cmd.id }
            if (current != null) manager.updateShortcuts(listOf(current))
        }
        val missing = wantedIds - existing
        if (missing.isNotEmpty()) {
            manager.addDynamicShortcuts(list.filter { it.id in missing })
        }
    }

    private fun removeQuickShortcut(id: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) return
        getSystemService(ShortcutManager::class.java).removeDynamicShortcuts(listOf(id))
    }

    private fun pendingQuickCommand(id: String): QuickCommand? =
        quickCommands.firstOrNull { it.id == id }

    // ---------- 小米云直连 ----------

    /** 启动时恢复已保存的米家登录态，先用本地缓存渲染再后台刷新 */
    private fun restoreMi() {
        if (!store.loadMiRemember()) return
        val cred = store.loadMiCred() ?: return
        try {
            val obj = JSONObject(cred)
            val client = MiCloudClient(obj.optString("region").ifBlank { store.loadMiRegion() })
            client.restore(obj)
            if (!client.isLoggedIn()) return
            miClient = client
            miUser = store.loadMiAccount()
            miRegion = client.region
            miRemember = true
            miStatus = MiStatus.ONLINE
            store.loadMiDevices()?.let { applyMiDevicesJson(it) }
            store.loadMiProps()?.let { applyMiPropsJson(it) }
            store.loadMiSpeakers()?.let { applyMiSpeakersJson(it) }
        } catch (e: Exception) {
            return
        }
    }

    fun miStatusText(): String = when (miStatus) {
        MiStatus.LOGGED_OUT -> "未登录小米账号。登录后米家云端设备会出现在设备页。"
        MiStatus.LOGGING_IN -> "正在登录小米云…"
        MiStatus.ONLINE -> "已登录 · ${miDevices.size} 台云端设备" +
            (if (miClient?.minaOk == true) " · ${miSpeakers.size} 台小爱" else "")
        MiStatus.ERROR -> "米家连接异常：$miStatusExtra"
    }

    /** 登录入口（我的页）。验证码/二次验证分支由 mine 页 UI 承接 */
    fun miConnect(user: String, pass: String, region: String, remember: Boolean) {
        if (user.isBlank() || pass.isBlank()) {
            mine.setMiStatus("请输入小米账号和密码。")
            return
        }
        miUser = user
        miPass = pass
        miRegion = region
        miRemember = remember
        miStatus = MiStatus.LOGGING_IN
        mine.setMiStatus("正在登录小米云（${regionLabel(region)}）…")
        pushUpdate()
        miWorker.execute { miLoginAttempt(null) }
    }

    fun miConnectCaptcha(code: String) {
        val client = pendingClient
        if (client == null || code.isBlank()) {
            mine.setMiStatus("请先获取验证码图片再提交。")
            return
        }
        mine.setMiStatus("正在校验验证码…")
        miWorker.execute { miLoginAttempt(code, client) }
    }

    fun miRetryLogin() {
        mine.setMiStatus("正在重新登录…")
        miStatus = MiStatus.LOGGING_IN
        pushUpdate()
        miWorker.execute { miLoginAttempt(null) }
    }

    private fun miLoginAttempt(captcha: String?, existing: MiCloudClient? = null) {
        try {
            val client = existing ?: MiCloudClient(miRegion)
            pendingClient = client
            client.login(miUser, miPass, captcha)
            onMiLoginSuccess(client)
        } catch (e: MiAuthException) {
            // 验证码/二次验证流程要保留 pendingClient 以便带上下文重试
            if (e.kind != MiAuthException.Kind.NEED_CAPTCHA && e.kind != MiAuthException.Kind.NEED_VERIFY) {
                pendingClient = null
            }
            runOnUiThread {
                when (e.kind) {
                    MiAuthException.Kind.NEED_CAPTCHA -> mine.showMiCaptcha(e.message ?: "需要输入验证码")
                    MiAuthException.Kind.NEED_VERIFY -> mine.showMiVerify(e.verifyUrl, e.message ?: "需要二次验证")
                    else -> mine.setMiStatus("登录失败：${e.message}")
                }
                miStatus = if (e.kind == MiAuthException.Kind.NEED_CAPTCHA) MiStatus.LOGGING_IN else MiStatus.ERROR
                miStatusExtra = e.message ?: ""
                pushUpdate()
            }
        } catch (e: Exception) {
            pendingClient = null
            runOnUiThread {
                miStatus = MiStatus.ERROR
                miStatusExtra = e.message ?: "网络错误"
                mine.setMiStatus("登录失败：${e.message}")
                pushUpdate()
            }
        }
    }

    /** 验证码图片（登录流程中展示用） */
    fun miCaptchaImage(): ByteArray? = pendingClient?.captchaImage

    private fun onMiLoginSuccess(client: MiCloudClient) {
        miClient = client
        miStatus = MiStatus.ONLINE
        miStatusExtra = ""
        runOnUiThread {
            store.saveMiRegion(client.region)
            store.saveMiAccount(miUser)
            if (miRemember) {
                if (!store.saveMiCred(client.credJson(includePassword = true))) {
                    store.saveMiRemember(false)
                    mine.setMiStatus("已登录（凭据保存失败，重启后需重新登录）")
                } else {
                    store.saveMiRemember(true)
                }
            } else {
                store.clearMiCred()
            }
            mine.hideMiCaptcha()
            mine.refreshMiCard()
            pushUpdate()
        }
        try {
            miLoadAll(client)
        } catch (e: Exception) {
            runOnUiThread {
                miStatusExtra = e.message ?: ""
                mine.setMiStatus("登录成功，但读取设备失败：${e.message}")
            }
        }
    }

    fun miLogout() {
        miClient = null
        miStatus = MiStatus.LOGGED_OUT
        miStatusExtra = ""
        miDevices = emptyList()
        miSpeakers = emptyList()
        miSpecs.clear()
        miPropMap.clear()
        miOldMap.clear()
        miSpeakerStatusMap.clear()
        store.clearMiCred()
        store.saveMiRemember(false)
        pushUpdate()
    }

    /** 全量拉取：设备列表 → spec → 属性（miWorker 串行） */
    private fun miLoadAll(client: MiCloudClient) {
        if (!miBusy.compareAndSet(false, true)) return
        try {
            loadMiDevices(client)
            pollMiProps(client)
            runOnUiThread { pushUpdate() }
        } catch (e: MiAuthException) {
            runOnUiThread { miAuthError(e) }
        } catch (e: Exception) {
            runOnUiThread {
                miStatusExtra = e.message ?: ""
                mine.setMiStatus("读取米家设备失败：${e.message}")
            }
        } finally {
            miBusy.set(false)
        }
    }

    private fun miPoll() {
        val client = miClient ?: return
        if (!miBusy.compareAndSet(false, true)) return
        try {
            if (System.currentTimeMillis() - miLastDevicesLoad > 300_000) loadMiDevices(client)
            pollMiProps(client)
            runOnUiThread { pushUpdate() }
        } catch (e: MiAuthException) {
            runOnUiThread { miAuthError(e) }
        } catch (e: Exception) {
            // 轮询失败保持在线状态，下次再试
        } finally {
            miBusy.set(false)
        }
    }

    fun miRefreshNow() {
        val client = miClient ?: return
        miWorker.execute {
            if (!miBusy.compareAndSet(false, true)) return@execute
            try {
                loadMiDevices(client)
                pollMiProps(client)
                runOnUiThread { pushUpdate() }
            } catch (e: Exception) {
            } finally {
                miBusy.set(false)
            }
        }
    }

    private fun miAuthError(e: MiAuthException) {
        miStatus = MiStatus.ERROR
        miStatusExtra = e.message ?: "登录已过期"
        mine.setMiStatus("米家登录已失效：${e.message}，请重新登录。")
        pushUpdate()
    }

    private fun loadMiDevices(client: MiCloudClient) {
        val list = client.deviceList()
        val parsed = mutableListOf<MiDevice>()
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            if (MiDevice.isHidden(o)) continue
            parsed.add(MiDevice.fromJson(o))
        }
        var speakers = emptyList<MiSpeaker>()
        if (client.minaOk) {
            try {
                val arr = client.minaDeviceList()
                val sp = mutableListOf<MiSpeaker>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optString("deviceID").isNotBlank()) sp.add(MiSpeaker.fromJson(o))
                }
                speakers = sp
            } catch (e: Exception) {
                speakers = miSpeakers
            }
        }
        // 拉取缺失的 spec 描述（磁盘缓存 7 天）
        for (d in parsed) {
            if (d.urn.isBlank() || miSpecs.containsKey(d.urn)) continue
            MiSpecRepo.fetch(cacheDir, d.urn)?.let { miSpecs[d.urn] = it }
        }
        miDevices = parsed
        miSpeakers = speakers
        miLastDevicesLoad = System.currentTimeMillis()
        store.saveMiCache(
            miDevicesToJson().toString(),
            miPropsToJson().toString(),
            miSpeakersToJson().toString()
        )
    }

    private fun miDevicesToJson(): JSONArray {
        val arr = JSONArray()
        miDevices.forEach { d ->
            arr.put(
                JSONObject()
                    .put("did", d.did).put("name", d.name).put("model", d.model).put("urn", d.urn)
                    .put("isOnline", d.isOnline).put("room_name", d.room)
                    .put("parent_id", d.parentId).put("pid", d.pid)
            )
        }
        return arr
    }

    private fun miSpeakersToJson(): JSONArray {
        val arr = JSONArray()
        miSpeakers.forEach { s ->
            arr.put(
                JSONObject()
                    .put("deviceID", s.deviceID).put("miotDID", s.did)
                    .put("name", s.name).put("alias", s.name).put("address", s.address)
            )
        }
        return arr
    }

    private fun miPropsToJson(): JSONObject {
        val obj = JSONObject()
        miPropMap.forEach { (did, props) ->
            val p = JSONObject()
            props.forEach { (k, v) -> if (v != null) p.put(k, v) }
            obj.put(did, p)
        }
        return obj
    }

    private fun applyMiDevicesJson(raw: String) {
        try {
            val arr = JSONArray(raw)
            val list = mutableListOf<MiDevice>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("did").isBlank()) continue
                list.add(MiDevice.fromJson(o))
            }
            miDevices = list
        } catch (e: Exception) {
        }
    }

    private fun applyMiSpeakersJson(raw: String) {
        try {
            val arr = JSONArray(raw)
            val list = mutableListOf<MiSpeaker>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("deviceID").isBlank()) continue
                list.add(MiSpeaker.fromJson(o))
            }
            miSpeakers = list
        } catch (e: Exception) {
        }
    }

    private fun applyMiPropsJson(raw: String) {
        try {
            val obj = JSONObject(raw)
            obj.keys().forEach { did ->
                val props = obj.optJSONObject(did) ?: return@forEach
                val map = miPropMap.getOrPut(did) { ConcurrentHashMap() }
                props.keys().forEach { key -> map[key] = props.opt(key) }
            }
        } catch (e: Exception) {
        }
    }

    /** 轮询属性：可写+白名单可读，分块轮转，每轮最多 2 块；老设备走 batchdevicedatas（每 4 轮一次） */
    private fun pollMiProps(client: MiCloudClient) {
        miPollCount++
        val params = JSONArray()
        for (d in miDevices) {
            val spec = miSpecs[d.urn] ?: continue
            for (p in spec.interestingProps()) {
                if (!p.readable) continue
                params.put(JSONObject().put("did", d.did).put("siid", p.siid).put("piid", p.piid))
            }
        }
        val chunkSize = 100
        val chunks = mutableListOf<JSONArray>()
        var idx = 0
        while (idx < params.length()) {
            val chunk = JSONArray()
            val end = minOf(idx + chunkSize, params.length())
            for (i in idx until end) chunk.put(params.getJSONObject(i))
            chunks.add(chunk)
            idx = end
        }
        if (chunks.isNotEmpty()) {
            val take = if (chunks.size <= 2) chunks else {
                val out = mutableListOf<JSONArray>()
                repeat(2) { n -> out.add(chunks[(miPropCursor + n) % chunks.size]) }
                out
            }
            miPropCursor = (miPropCursor + (if (chunks.size <= 2) chunks.size else 2)) % chunks.size
            for (chunk in take) {
                try {
                    val result = client.propGet(chunk)
                    for (i in 0 until result.length()) {
                        val item = result.optJSONObject(i) ?: continue
                        val did = item.optString("did")
                        val code = item.optInt("code", 0)
                        if (code != 0) continue
                        val key = "${item.optInt("siid")}:${item.optInt("piid")}"
                        val value = item.opt("value") ?: continue
                        miPropMap.getOrPut(did) { ConcurrentHashMap() }[key] = value
                    }
                } catch (e: Exception) {
                    break
                }
            }
        }
        // 老设备（无 spec）云端只读状态
        val oldDevices = miDevices.filter { it.isOldDevice }
        if (oldDevices.isNotEmpty() && miPollCount % 4 == 1) {
            try {
                val entries = JSONArray()
                for (d in oldDevices) {
                    entries.put(
                        JSONObject().put("did", d.did)
                            .put("props", JSONArray(OLD_DEVICE_PROPS))
                    )
                }
                val result = client.batchDeviceDatas(entries)
                result.keys().forEach { did ->
                    val props = result.optJSONObject(did) ?: return@forEach
                    val map = miOldMap.getOrPut(did) { ConcurrentHashMap() }
                    props.keys().forEach { key ->
                        val v = props.opt(key)
                        if (v != null && v != JSONObject.NULL) map[key] = v
                    }
                }
            } catch (e: Exception) {
            }
        }
        store.saveMiCache(
            miDevicesToJson().toString(),
            miPropsToJson().toString(),
            miSpeakersToJson().toString()
        )
    }

    // ---------- 米家控制通道 ----------

    fun miSpecOf(d: MiDevice): MiSpec? = miSpecs[d.urn]

    /** 详情浮层打开时确保 spec 就绪；缺失则后台拉取后回调重建 */
    fun ensureMiSpec(d: MiDevice) {
        if (d.urn.isBlank() || miSpecs.containsKey(d.urn)) return
        if (!miSpecFetching.add(d.urn)) return
        miWorker.execute {
            val spec = MiSpecRepo.fetch(cacheDir, d.urn)
            if (spec != null) miSpecs[d.urn] = spec
            miSpecFetching.remove(d.urn)
            runOnUiThread {
                if (miSheet.isOpen && miSheet.currentDevice()?.did == d.did) miSheet.rebuild()
            }
        }
    }

    fun miPropValue(did: String, siid: Int, piid: Int): Any? = miPropMap[did]?.get("$siid:$piid")

    fun miOldDeviceValues(did: String): Map<String, Any?> = miOldMap[did] ?: emptyMap()

    fun miPowerOn(d: MiDevice): Boolean {
        val power = miSpecs[d.urn]?.powerProp() ?: return false
        val v = miPropValue(d.did, power.siid, power.piid)
        return v == true || v?.toString() == "1"
    }

    fun miSetPower(d: MiDevice, on: Boolean, msg: String?) {
        val power = miSpecs[d.urn]?.powerProp() ?: run {
            Toast.makeText(this, "该设备没有可用的开关属性", Toast.LENGTH_SHORT).show()
            return
        }
        miSetProp(d, power, on, msg)
    }

    fun miSetProp(d: MiDevice, prop: MiProp, value: Any, msg: String?) {
        val client = miClient ?: run {
            Toast.makeText(this, "请先到「我的」页登录小米账号", Toast.LENGTH_SHORT).show()
            return
        }
        miWorker.execute {
            try {
                val params = JSONArray().put(
                    JSONObject().put("did", d.did).put("siid", prop.siid).put("piid", prop.piid).put("value", value)
                )
                val resp = client.propSet(params)
                val item = resp.optJSONArray("result")?.optJSONObject(0)
                val code = item?.optInt("code", 0) ?: 0
                runOnUiThread {
                    if (code == 0) {
                        miPropMap.getOrPut(d.did) { ConcurrentHashMap() }[prop.key] = value
                        if (msg != null) Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        miRefreshNow()
                    } else {
                        Toast.makeText(this, "设置失败（$code ${item?.optString("message")}）", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: MiAuthException) {
                runOnUiThread { miAuthError(e) }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "控制失败：${e.message}", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    fun miDoAction(d: MiDevice, action: MiAction, msg: String?) {
        val client = miClient ?: run {
            Toast.makeText(this, "请先到「我的」页登录小米账号", Toast.LENGTH_SHORT).show()
            return
        }
        miWorker.execute {
            try {
                client.doAction(d.did, action.siid, action.aiid, JSONArray())
                runOnUiThread {
                    if (msg != null) Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    miRefreshNow()
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "操作失败：${e.message}", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    fun miToggle(d: MiDevice) {
        if (!miPowerOn(d) && miSpecs[d.urn]?.powerProp() == null) {
            openMiSheet(d)
            return
        }
        miSetPower(d, !miPowerOn(d), null)
    }

    fun miFavoriteDevices(): List<MiDevice> =
        favorites.filter { it.startsWith("mi:") && !it.startsWith("mi:speaker:") }
            .mapNotNull { fav -> miDevices.firstOrNull { it.favId == fav } }

    fun openMiSheet(d: MiDevice) {
        voice.close()
        miSpeakerSheet.close()
        miSheet.open(d)
    }

    fun openMiSpeaker(s: MiSpeaker) {
        voice.close()
        miSheet.close()
        miSpeakerSheet.open(s)
    }

    fun showMiMenu(anchor: View, d: MiDevice) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(if (isFavorite(d.favId)) "从常用移除" else "加入常用")
        menu.menu.add("设备详情")
        menu.setOnMenuItemClickListener { item ->
            when (item.title.toString()) {
                "加入常用" -> setFavorite(d.favId, true)
                "从常用移除" -> setFavorite(d.favId, false)
                "设备详情" -> openMiSheet(d)
            }
            true
        }
        menu.show()
    }

    // ---------- 小爱音箱 ----------

    private fun speakerSpec(s: MiSpeaker): MiSpec? = miDevices.firstOrNull { it.did == s.did }?.let { miSpecs[it.urn] }

    fun miSpeakerStatus(s: MiSpeaker): JSONObject? = miSpeakerStatusMap[s.deviceID]

    fun miSpeakerPlaying(s: MiSpeaker): Boolean = miSpeakerStatus(s)?.optInt("status", 0) == 1

    fun miSpeakerVolume(s: MiSpeaker): Int {
        val st = miSpeakerStatus(s)
        if (st != null && st.has("volume")) return st.optInt("volume", 0).coerceIn(0, 100)
        val dev = miDevices.firstOrNull { it.did == s.did } ?: return 0
        val spec = miSpecs[dev.urn] ?: return 0
        for (service in spec.services) {
            for (p in service.props) {
                if (p.name == "volume") {
                    return (miPropValue(dev.did, p.siid, p.piid) as? Number)?.toInt()?.coerceIn(0, 100) ?: 0
                }
            }
        }
        return 0
    }

    fun miSpeakerStatusText(s: MiSpeaker): String {
        val st = miSpeakerStatus(s) ?: return "正在获取播放状态…"
        val song = st.optJSONObject("song")
        val title = song?.optString("title")?.takeIf { it.isNotBlank() && it != "null" }
        return when (st.optInt("status", -1)) {
            1 -> "播放中" + (title?.let { " · $it" } ?: "")
            2 -> "已暂停" + (title?.let { " · $it" } ?: "")
            0 -> "未播放"
            else -> "状态未知"
        }
    }

    fun miSpeakerSupportsTts(s: MiSpeaker): Boolean {
        val spec = speakerSpec(s) ?: return false
        return spec.services.any { svc -> svc.actions.any { it.name == "play-text" || it.name == "execute-text-directive" } }
    }

    fun minaRefreshStatus(s: MiSpeaker) {
        val client = miClient ?: return
        if (!client.minaOk) return
        miWorker.execute {
            try {
                val resp = client.minaUbus(s.deviceID, "mediaplayer", "player_get_play_status", "{}")
                var info = resp.optJSONObject("data")?.optJSONObject("info")
                if (info == null) {
                    val dataStr = resp.optJSONObject("data")?.optString("info")
                    if (!dataStr.isNullOrBlank()) info = runCatching { JSONObject(dataStr) }.getOrNull()
                }
                if (info != null) {
                    val st = JSONObject()
                        .put("status", info.optInt("status", 0))
                        .put("volume", info.optInt("volume", 0))
                        .put("song", info.optJSONObject("play_song_detail") ?: JSONObject())
                    miSpeakerStatusMap[s.deviceID] = st
                }
                runOnUiThread { if (miSpeakerSheet.isOpen) miSpeakerSheet.rebuild() }
            } catch (e: Exception) {
            }
        }
    }

    private fun findSpeakerAction(s: MiSpeaker, name: String): MiAction? =
        speakerSpec(s)?.services?.flatMap { it.actions }?.firstOrNull { it.name == name }

    fun miSpeakerPlayPause(s: MiSpeaker) {
        val client = miClient ?: return
        val dev = miDevices.firstOrNull { it.did == s.did }
        miWorker.execute {
            try {
                val playing = miSpeakerPlaying(s)
                val actionName = if (playing) "pause" else "play"
                var ok = false
                val action = findSpeakerAction(s, actionName)
                if (dev != null && action != null) {
                    client.doAction(dev.did, action.siid, action.aiid, JSONArray())
                    ok = true
                } else if (playing) {
                    client.minaUbus(s.deviceID, "mediaplayer", "player_pause", "{}")
                    ok = true
                }
                runOnUiThread {
                    if (ok) minaRefreshStatus(s)
                    else Toast.makeText(this, "该音箱不支持此操作", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "控制失败：${e.message}", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    fun miSpeakerAction(s: MiSpeaker, name: String) {
        val client = miClient ?: return
        val dev = miDevices.firstOrNull { it.did == s.did }
        miWorker.execute {
            try {
                val action = findSpeakerAction(s, name)
                if (dev != null && action != null) {
                    client.doAction(dev.did, action.siid, action.aiid, JSONArray())
                    runOnUiThread { minaRefreshStatus(s) }
                } else {
                    runOnUiThread { Toast.makeText(this, "该音箱不支持此操作", Toast.LENGTH_SHORT).show() }
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "操作失败：${e.message}", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    fun miSpeakerSetVolume(s: MiSpeaker, value: Int) {
        val client = miClient ?: return
        val dev = miDevices.firstOrNull { it.did == s.did }
        miWorker.execute {
            try {
                var ok = false
                if (dev != null) {
                    val spec = miSpecs[dev.urn]
                    val prop = spec?.services?.flatMap { it.props }?.firstOrNull { it.name == "volume" && it.writable }
                    if (prop != null) {
                        client.propSet(
                            JSONArray().put(
                                JSONObject().put("did", dev.did).put("siid", prop.siid)
                                    .put("piid", prop.piid).put("value", value)
                            )
                        )
                        ok = true
                    }
                }
                if (!ok) {
                    client.minaUbus(s.deviceID, "mediaplayer", "player_set_volume", JSONObject().put("volume", value).toString())
                    ok = true
                }
                runOnUiThread {
                    miSpeakerStatusMap[s.deviceID]?.put("volume", value)
                    if (miSpeakerSheet.isOpen) miSpeakerSheet.rebuild()
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "设置失败：${e.message}", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    fun miSpeakerTts(s: MiSpeaker, text: String) {
        val client = miClient ?: return
        val dev = miDevices.firstOrNull { it.did == s.did }
        miWorker.execute {
            try {
                val action = findSpeakerAction(s, "play-text")
                    ?: findSpeakerAction(s, "execute-text-directive")
                if (dev == null || action == null) {
                    runOnUiThread { Toast.makeText(this, "该音箱不支持文字播报", Toast.LENGTH_SHORT).show() }
                    return@execute
                }
                val spec = miSpecs[dev.urn]
                val ins = JSONArray()
                for (piid in action.ins) {
                    val prop = spec?.services?.flatMap { it.props }?.firstOrNull { it.piid == piid }
                    ins.put(if (prop?.format?.startsWith("string") == true) text else 0)
                }
                client.doAction(dev.did, action.siid, action.aiid, ins)
                runOnUiThread { Toast.makeText(this, "已发送播报", Toast.LENGTH_SHORT).show() }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "播报失败：${e.message}", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    // ---------- 常用设备 ----------

    fun isFavorite(id: String): Boolean = id in favorites

    fun setFavorite(id: String, fav: Boolean) {
        if (fav) favorites.add(id) else favorites.remove(id)
        store.saveFavorites(favorites)
        pushUpdate()
    }

    fun showEntityMenu(anchor: View, e: Entity) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(if (isFavorite(e.id)) "从常用移除" else "加入常用")
        menu.menu.add("设备详情")
        menu.setOnMenuItemClickListener { item ->
            when (item.title.toString()) {
                "加入常用" -> setFavorite(e.id, true)
                "从常用移除" -> setFavorite(e.id, false)
                "设备详情" -> openSheet(e)
            }
            true
        }
        menu.show()
    }

    // ---------- 浮层 ----------

    fun showVoice(open: Boolean, autoListen: Boolean = false) {
        if (open) {
            sheet.close()
            miSheet.close()
            voice.open(autoListen)
        } else {
            voice.close()
        }
    }

    fun openSheet(e: Entity) {
        voice.close()
        miSheet.close()
        sheet.open(e)
    }

    fun queueCommand(cmd: String) {
        pendingCommand = cmd
    }

    private fun handleIntent(intent: Intent?) {
        val cmd = intent?.getStringExtra("cmd")?.takeIf { it.isNotBlank() }
        val quickId = intent?.getStringExtra("quick")?.takeIf { it.isNotBlank() }
        if (cmd == null && quickId == null) return
        if (quickId != null) {
            // 桌面快捷方式入口：连上 HA 后执行对应指令
            when {
                token.isBlank() -> {
                    showVoice(false)
                    toast("请先到「我的」页连接 Home Assistant")
                }
                entities.isNotEmpty() -> pendingQuickCommand(quickId)?.let { runQuickCommand(it) }
                else -> {
                    pendingQuick = quickId
                    loadEntities(true)
                }
            }
            return
        }
        val text = cmd ?: return
        showVoice(true)
        pendingCommand = text
        when {
            token.isBlank() -> voice.message("已收到「$text」，请先到「我的」页连接 Home Assistant")
            text == "语音" -> voice.startListening()
            entities.isNotEmpty() -> {
                pendingCommand = null
                voice.runText(text)
            }
            else -> loadEntities(true)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) voice.onMicPermission(grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        when {
            quickSheet.isOpen -> quickSheet.close()
            miSpeakerSheet.isOpen -> miSpeakerSheet.close()
            miSheet.isOpen -> miSheet.close()
            sheet.isOpen -> sheet.close()
            voice.isOpen -> voice.close()
            camera.onBack() -> Unit
            else -> super.onBackPressed()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(refreshLoop)
        voice.shutdown()
        camera.shutdown()
        worker.shutdownNow()
        miWorker.shutdownNow()
        super.onDestroy()
    }

    private fun matchParent() = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)

    fun showToast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    fun regionLabel(region: String): String = when (region) {
        "cn" -> "中国大陆"
        "sg" -> "新加坡"
        "us" -> "美国"
        "de" -> "德国"
        "tw" -> "台湾"
        "ru" -> "俄罗斯"
        "i2" -> "印度"
        else -> region
    }

    companion object {
        const val REQ_MIC = 11
        private val OLD_DEVICE_PROPS = listOf(
            "prop.power", "prop.mode", "prop.temperature", "prop.humidity",
            "prop.brightness", "prop.volume", "prop.status"
        )
    }
}
