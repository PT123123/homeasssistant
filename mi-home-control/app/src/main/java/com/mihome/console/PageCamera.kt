package com.mihome.console

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.view.Gravity
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.mihome.console.camera.Analyzer
import com.mihome.console.camera.CameraService
import com.mihome.console.camera.ClipAnalyzer
import com.mihome.console.camera.ClipService
import com.mihome.console.camera.CredStore
import com.mihome.console.camera.EventReporter
import com.mihome.console.camera.Go2rtc
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * 摄像头页（第五 Tab）：由 xiaomicamera 并入。
 *
 * 复用移植过来的 Go2rtc / Analyzer / CameraService，界面换成米家控制台的 Theme 控件工厂。
 * 小米账号登录在 WebView 里以 go2rtc 同源完成，token 由 CredStore 加密落盘，
 * 与「我的」页米家云直连的凭据互相独立。
 *
 * 另有独立的「存量录像」区：从系统文件选择器选已有录像或整个目录，交给 ClipService
 * 离线抽帧分析。这一路不启动 go2rtc、不需要账号、不影响实时采集，事件与日报和实时合并。
 */
class PageCamera(private val main: MainActivity, private val theme: Theme) {

    companion object {
        private const val REQ_FILES = 941
        private const val REQ_TREE = 942
        private const val REQ_NOTIFY = 913
    }

    val root = FrameLayout(main)

    private val web = WebView(main)
    private val statusText: TextView
    private val clipStatus: TextView
    private val preview: ImageView
    private val haInput = theme.input("HA webhook 地址（留空则只在本机记录）", false)
    private val fpsInput = theme.input("抽样帧率（帧/秒，默认 1）", false)

    @Volatile private var online = false
    @Volatile private var consumers = -1
    private var probe: Thread? = null
    private var webOpen = false

    init {
        val scroll = ScrollView(main).apply { setBackgroundColor(theme.bg) }
        val inner = LinearLayout(main).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(theme.dp(20), theme.dp(16), theme.dp(20), theme.dp(104))
        }
        scroll.addView(inner)

        inner.addView(theme.label("摄像头", 24, theme.text, true), theme.margin(0, 0, 0, 2))
        inner.addView(
            theme.label("本机取流 · 运动分析 · 日报，不依赖电脑或 Home Assistant 服务端", 12, theme.muted),
            theme.margin(0, 0, 0, 14)
        )

        // 实时画面
        preview = ImageView(main).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(theme.surfaceSoft)
            alpha = 1f
        }
        val previewCard = theme.card().apply { setPadding(theme.dp(8), theme.dp(8), theme.dp(8), theme.dp(8)) }
        previewCard.addView(preview, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, theme.dp(190)))
        inner.addView(previewCard, theme.margin(0, 0, 0, 12))
        inner.addView(
            theme.label("画面每 1.5 秒刷新一次，未启动或未登录时保持空白", 11, theme.muted),
            theme.margin(0, 0, 0, 12)
        )

        // 状态卡
        statusText = theme.label("", 12, theme.muted).apply {
            typeface = Typeface.MONOSPACE
            setLineSpacing(theme.dpf(4f), 1f)
        }
        val statusCard = theme.card().apply { setPadding(theme.dp(14), theme.dp(14), theme.dp(14), theme.dp(14)) }
        statusCard.addView(statusText)
        inner.addView(statusCard, theme.margin(0, 0, 0, 14))

        // 操作按钮
        inner.addView(buttonRow(
            "启动采集" to { launch(CameraService.ACTION_START); toast("正在启动采集服务") },
            "停止采集" to { launch(CameraService.ACTION_STOP); toast("已停止") }
        ), theme.margin(0, 0, 0, 8))
        inner.addView(buttonRow(
            "登录小米账号" to { openLogin() },
            "重载摄像头流" to { launch(CameraService.ACTION_RESTART); toast("已重载") }
        ), theme.margin(0, 0, 0, 8))
        inner.addView(buttonRow(
            "查看今日日报" to { openReport() },
            "清除本机凭据" to {
                CredStore.clear(main)
                launch(CameraService.ACTION_STOP)
                toast("凭据已清除，下次启动需重新登录")
                refreshText()
            }
        ), theme.margin(0, 0, 0, 16))

        // 存量录像（离线分析）
        val clipCard = theme.card().apply { setPadding(theme.dp(14), theme.dp(14), theme.dp(14), theme.dp(14)) }
        clipCard.addView(theme.label("存量录像（离线分析）", 15, theme.text, true), theme.margin(0, 0, 0, 6))
        clipCard.addView(
            theme.label(
                "选已有录像或整个目录，按文件/目录名还原时间，产出与实时同格式的事件、日报和回看索引。" +
                    "源文件只读，不启动 go2rtc、不需要小米账号；同一天的实时事件与存量事件会合并。",
                11, theme.muted
            ),
            theme.margin(0, 0, 0, 10)
        )
        fpsInput.setText(String.format(java.util.Locale.CHINA, "%.2f", ClipAnalyzer.sampleFps(main)))
        clipCard.addView(fpsInput, theme.margin(0, 0, 0, 8))
        clipCard.addView(buttonRow(
            "选择录像文件" to { pickFiles() },
            "选择录像目录" to { pickTree() }
        ), theme.margin(0, 0, 0, 6))
        clipCard.addView(buttonRow(
            "重扫上次目录" to { rescanTree() },
            "取消分析" to {
                launchClip(Intent(main, ClipService::class.java).setAction(ClipService.ACTION_CANCEL))
                toast("已请求取消")
            }
        ), theme.margin(0, 0, 0, 6))
        clipCard.addView(buttonRow(
            "查看历史日报" to { openHistoryReport() },
            "查看回看索引" to { openIndex() }
        ), theme.margin(0, 0, 0, 10))
        clipStatus = theme.label("", 11, theme.muted).apply {
            typeface = Typeface.MONOSPACE
            setLineSpacing(theme.dpf(3f), 1f)
        }
        clipCard.addView(clipStatus)
        inner.addView(clipCard, theme.margin(0, 0, 0, 12))

        // 可选：上报到 Home Assistant
        val haCard = theme.card().apply { setPadding(theme.dp(14), theme.dp(14), theme.dp(14), theme.dp(14)) }
        haCard.addView(theme.label("上报到 Home Assistant（可选）", 15, theme.text, true), theme.margin(0, 0, 0, 6))
        haCard.addView(
            theme.label("填入 xiaomi_camera 集成生成的 webhook 地址，运动事件会实时推送成 HA 传感器；留空则只在手机本地记录。存量录像的历史事件不推送。", 11, theme.muted),
            theme.margin(0, 0, 0, 10)
        )
        haInput.setText(EventReporter.url(main))
        haCard.addView(haInput, theme.margin(0, 0, 0, 10))
        val saveHa = theme.button("保存上报地址", true)
        saveHa.setOnClickListener {
            val device = CredStore.get(main, CredStore.DEVICE, "")
            EventReporter.configure(main, haInput.text.toString(), if (device.isEmpty()) "livingroom" else device)
            toast(if (haInput.text.toString().isBlank()) "已关闭上报" else "已保存，事件将推送到 HA")
        }
        haCard.addView(saveHa, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, theme.dp(42)))
        inner.addView(haCard, theme.margin(0, 0, 0, 8))

        root.addView(scroll, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        web.apply {
            visibility = View.GONE
            setBackgroundColor(theme.surface)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            @Suppress("DEPRECATION")
            settings.allowUniversalAccessFromFileURLs = true
            webViewClient = WebViewClient()
            addJavascriptInterface(Bridge(), "XiaomiAuth")
        }
        root.addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        if (Build.VERSION.SDK_INT >= 33 &&
            main.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            main.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
        }
        Analyzer.ensureReport(main)
        refreshText()
        refreshClip()
    }

    private fun buttonRow(vararg buttons: Pair<String, () -> Unit>): LinearLayout =
        LinearLayout(main).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            buttons.forEach { (title, action) ->
                val b = theme.button(title, false)
                b.setOnClickListener { action() }
                addView(b, LinearLayout.LayoutParams(0, theme.dp(42), 1f).apply {
                    setMargins(theme.dp(4), 0, theme.dp(4), 0)
                })
            }
        }

    private fun launch(action: String) {
        val i = Intent(main, CameraService::class.java).setAction(action)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) main.startForegroundService(i)
        else main.startService(i)
    }

    private fun launchClip(i: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) main.startForegroundService(i)
        else main.startService(i)
    }

    // ---------------- 存量录像 ----------------

    private fun pickFiles() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf("video/mp4", "video/x-matroska", "video/avi", "video/quicktime", "video/mp2t", "video/*")
            )
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            main.startActivityForResult(i, REQ_FILES)
        } catch (e: Exception) {
            toast("打不开文件选择器：${e.message}")
        }
    }

    private fun pickTree() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            main.startActivityForResult(i, REQ_TREE)
        } catch (e: Exception) {
            toast("打不开目录选择器：${e.message}")
        }
    }

    private fun rescanTree() {
        val tree = ClipAnalyzer.lastTree(main)
        if (tree.isEmpty()) {
            toast("还没有选过目录，请先点「选择录像目录」")
            return
        }
        startClips(null, tree)
        toast("正在重扫上次目录（已处理过的文件会自动跳过）")
    }

    private fun persist(uri: Uri) {
        try {
            main.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (ignored: Exception) {
        }
    }

    /** 由 MainActivity.onActivityResult 转发。 */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (resultCode != Activity.RESULT_OK || data == null) return
        when (requestCode) {
            REQ_FILES -> {
                val uris = mutableListOf<Uri>()
                data.clipData?.let { cd ->
                    for (k in 0 until cd.itemCount) cd.getItemAt(k).uri?.let { uris.add(it) }
                }
                if (uris.isEmpty()) data.data?.let { uris.add(it) }
                if (uris.isEmpty()) {
                    toast("没有选中文件")
                    return
                }
                uris.forEach { persist(it) }
                startClips(uris, null)
            }
            REQ_TREE -> {
                val tree = data.data ?: return
                persist(tree)
                ClipAnalyzer.setLastTree(main, tree.toString())
                startClips(null, tree.toString())
            }
        }
        refreshClip()
    }

    private fun startClips(uris: List<Uri>?, tree: String?) {
        val fps = fpsInput.text.toString().trim().toFloatOrNull() ?: 1f
        ClipAnalyzer.setSampleFps(main, fps)
        val i = Intent(main, ClipService::class.java).setAction(ClipService.ACTION_ANALYZE)
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (!uris.isNullOrEmpty()) {
            i.putStringArrayListExtra(ClipService.EXTRA_URIS, ArrayList(uris.map { it.toString() }))
            i.clipData = ClipData.newUri(main.contentResolver, "录像", uris[0]).apply {
                for (k in 1 until uris.size) addItem(ClipData.Item(uris[k]))
            }
        }
        if (tree != null) {
            i.putExtra(ClipService.EXTRA_TREE, tree)
            val u = Uri.parse(tree)
            if (i.clipData == null) i.clipData = ClipData.newUri(main.contentResolver, "录像目录", u)
            else i.clipData?.addItem(ClipData.Item(u))
        }
        launchClip(i)
        toast(if (uris.isNullOrEmpty()) "已提交目录，开始离线分析" else "已提交 ${uris.size} 个文件，开始离线分析")
    }

    private fun refreshClip() {
        val txt = when {
            ClipAnalyzer.busy -> "运行中 " + ClipAnalyzer.done + "/" + maxOf(1, ClipAnalyzer.total) +
                " · " + ClipAnalyzer.frames + " 帧 · " + ClipAnalyzer.events + " 事件" +
                (if (ClipAnalyzer.current.isEmpty()) "" else "\n当前：" + ClipAnalyzer.current)
            ClipAnalyzer.summary.isNotEmpty() -> ClipAnalyzer.summary
            else -> "未运行（不启动 go2rtc，不需要小米账号）"
        }
        clipStatus.text = txt +
            (if (ClipAnalyzer.error.isEmpty()) "" else "\n最近失败：" + ClipAnalyzer.error)
    }

    private fun openHistoryReport() {
        val days = ClipAnalyzer.reportDays(main)
        if (days.isEmpty()) {
            toast("还没有生成任何日报")
            return
        }
        AlertDialog.Builder(main).setTitle("选择日报日期").setItems(days.toTypedArray()) { _, which ->
            val d = days[which]
            webOpen = true
            web.visibility = View.VISIBLE
            web.loadUrl("file://" + ClipAnalyzer.reportFile(main, d).absolutePath)
        }.show()
    }

    private fun openIndex() {
        val days = ClipAnalyzer.reportDays(main)
        if (days.isEmpty()) {
            toast("还没有生成任何日报")
            return
        }
        AlertDialog.Builder(main).setTitle("选择回看索引日期").setItems(days.toTypedArray()) { _, which ->
            val d = days[which]
            val f = ClipAnalyzer.indexFile(main, d)
            val raw = try {
                f.readText(StandardCharsets.UTF_8)
            } catch (e: Exception) {
                "索引读取失败：${e.message}"
            }
            val esc = raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            val html = "<!doctype html><html lang='zh'><head><meta charset='utf-8'>" +
                "<meta name='viewport' content='width=device-width,initial-scale=1'><style>" +
                "body{background:#0f1115;color:#e5e7eb;font:12px/1.7 monospace;padding:14px}" +
                "pre{white-space:pre-wrap;word-break:break-all}</style></head><body><pre>" +
                esc + "</pre></body></html>"
            webOpen = true
            web.visibility = View.VISIBLE
            web.loadDataWithBaseURL("file://" + (f.parent ?: "") + "/", html, "text/html", "UTF-8", null)
        }.show()
    }

    // ---------------- 实时状态 ----------------

    private fun refreshText() {
        val uid = CredStore.get(main, CredStore.UID, "")
        val hasToken = CredStore.has(main, CredStore.TOKEN)
        val hasPass = CredStore.has(main, CredStore.PASS)
        val stream = CredStore.get(main, CredStore.STREAM, "")
        val masked = if (stream.isEmpty()) "（未发现设备）"
        else stream.replace(Regex("://[^@]*@"), "://***@")
        val lines = listOf(
            "服务      : " + (if (CameraService.running) "运行中" else "未启动") + "  (" + CameraService.state + ")",
            "go2rtc   : " + (if (online) "在线 127.0.0.1:" + Go2rtc.API_PORT else "离线") +
                    " · RTSP " + Go2rtc.RTSP_PORT,
            "小米账号  : " + (if (uid.isEmpty()) "未登录" else uid),
            "登录状态  : " + (if (hasToken) "token 已加密持久化" else if (hasPass) "已保存账号，启动时自动登录" else "未保存，请先登录"),
            "摄像头流  : $masked",
            "流连接数  : " + (if (consumers < 0) "—" else consumers.toString()),
            "已处理帧  : " + Analyzer.frames + " · 今日事件 " + Analyzer.eventsToday,
            "最近一帧  : " + (if (Analyzer.lastFrameAt.isEmpty()) "—" else Analyzer.lastFrameAt),
            "HA 上报   : " + (if (EventReporter.url(main).isEmpty()) "关闭" else "已启用"),
            if (Analyzer.lastError.isEmpty()) "" else "提示      : " + Analyzer.lastError
        )
        statusText.text = lines.filter { it.isNotEmpty() }.joinToString("\n")
    }

    private fun startProbe() {
        if (probe?.isAlive == true) return
        probe = Thread({
            while (!Thread.currentThread().isInterrupted) {
                val alive = Go2rtc.alive()
                online = alive
                consumers = if (alive) Go2rtc.consumers() else -1
                val jpg = if (alive) Go2rtc.frame() else null
                val bmp = jpg?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                main.runOnUiThread {
                    if (bmp != null) preview.setImageBitmap(bmp)
                    refreshText()
                    refreshClip()
                }
                try {
                    Thread.sleep(1500)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }, "camera-probe").apply { isDaemon = true; start() }
    }

    private fun openLogin() {
        if (!CameraService.running) launch(CameraService.ACTION_START)
        webOpen = true
        web.visibility = View.VISIBLE
        web.loadDataWithBaseURL(Go2rtc.BASE + "/", asset("login.html"), "text/html", "UTF-8", null)
    }

    private fun openReport() {
        Analyzer.ensureReport(main)
        webOpen = true
        web.visibility = View.VISIBLE
        web.loadUrl("file://" + Analyzer.todayReport(main).absolutePath)
    }

    private fun hideWeb() {
        webOpen = false
        web.visibility = View.GONE
        web.loadUrl("about:blank")
        refreshText()
    }

    private fun asset(name: String): String = try {
        main.assets.open(name).use { input ->
            val buf = ByteArrayOutputStream()
            val tmp = ByteArray(8192)
            var n: Int
            while (input.read(tmp).also { n = it } > 0) buf.write(tmp, 0, n)
            String(buf.toByteArray(), StandardCharsets.UTF_8)
        }
    } catch (e: Exception) {
        "<html><body>页面加载失败: ${e.message}</body></html>"
    }

    private fun onLoggedIn() {
        Thread({
            try {
                Thread.sleep(900)
            } catch (ignored: InterruptedException) {
            }
            val token = Go2rtc.parseToken(Go2rtc.readConfig(main))
            if (token.isNotEmpty()) CredStore.put(main, CredStore.TOKEN, token)
            val users = Go2rtc.users()
            if (users.isNotEmpty()) CredStore.put(main, CredStore.UID, users[0])
            val uid = CredStore.get(main, CredStore.UID, "")
            if (uid.isNotEmpty() && CredStore.get(main, CredStore.STREAM, "").isEmpty()) {
                val region = CredStore.get(main, CredStore.REGION, "cn")
                val url = Go2rtc.discoverCamera(uid, region)
                if (url.isNotEmpty()) {
                    CredStore.put(main, CredStore.STREAM, url)
                    CredStore.put(main, CredStore.DEVICE, url.replace(Regex("\\?.*"), ""))
                }
            }
            main.runOnUiThread {
                refreshText()
                launch(CameraService.ACTION_RESTART)
            }
        }, "camera-postlogin").apply { isDaemon = true; start() }
    }

    private inner class Bridge {
        @JavascriptInterface
        fun credentials(user: String, pass: String) {
            main.runOnUiThread {
                CredStore.put(main, CredStore.USER, user)
                CredStore.put(main, CredStore.PASS, pass)
                CredStore.put(main, CredStore.REGION, "cn")
            }
        }

        @JavascriptInterface
        fun loggedIn() {
            main.runOnUiThread { onLoggedIn() }
        }

        @JavascriptInterface
        fun close() {
            main.runOnUiThread { hideWeb() }
        }
    }

    fun onShow() {
        Analyzer.ensureReport(main)
        startProbe()
        refreshText()
        refreshClip()
    }

    /** @return true 表示已消费返回键（关闭内嵌 WebView）。 */
    fun onBack(): Boolean {
        if (!webOpen) return false
        hideWeb()
        return true
    }

    fun shutdown() {
        probe?.interrupt()
    }

    private fun toast(s: String) = Toast.makeText(main, s, Toast.LENGTH_SHORT).show()
}
