package com.mihome.console

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 我的页：HA 连接 + 米家账号（直连小米云）+ 本地数据与安全管理。
 */
class PageMine(private val main: MainActivity, private val theme: Theme) {

    val root = ScrollView(main)

    private val inner = LinearLayout(main)
    private val urlInput = theme.input("地址，例如 http://192.168.1.20:8123", false)
    private val tokenInput = theme.input("长期访问令牌", true)
    private val rememberBox: CheckBox
    private val statusLabel: TextView
    private val cacheLabel: TextView

    // 米家账号
    private var miRegion: String = main.store.loadMiRegion()
    private val miAccountInput = theme.input("小米账号（手机号 / 邮箱 / 小米 ID）", false)
    private val miPasswordInput = theme.input("小米账号密码", true)
    private lateinit var miRememberBox: CheckBox
    private lateinit var miStatusLabel: TextView
    private lateinit var miCaptchaRow: LinearLayout
    private lateinit var miCaptchaImage: ImageView
    private lateinit var miCaptchaInput: EditText
    private lateinit var miLogoutButton: LinearLayout

    init {
        root.setBackgroundColor(theme.bg)
        inner.orientation = LinearLayout.VERTICAL
        inner.setPadding(theme.dp(20), theme.dp(16), theme.dp(20), theme.dp(104))
        root.addView(inner)

        inner.addView(theme.label("我的", 24, theme.text, true), theme.margin(0, 0, 0, 2))
        inner.addView(theme.label("连接、账号、数据与安全都在这里。", 12, theme.muted), theme.margin(0, 0, 0, 14))

        // ---------- 米家账号（放最前，主入口） ----------
        inner.addView(buildMiCard(), theme.margin(0, 0, 0, 12))

        // ---------- Home Assistant ----------
        val connectCard = theme.card()
        connectCard.addView(theme.label("Home Assistant 连接", 16, theme.text, true), theme.margin(0, 0, 0, 10))
        urlInput.setText(main.store.loadUrl())
        connectCard.addView(urlInput, theme.margin(0, 0, 0, 10))
        connectCard.addView(tokenInput, theme.margin(0, 0, 0, 6))
        rememberBox = CheckBox(main).apply {
            text = "记住令牌（Keystore 加密保存在本机）"
            textSize = 13f
            setTextColor(theme.muted)
            buttonTintList = android.content.res.ColorStateList.valueOf(theme.accent)
            isChecked = main.store.loadRemember()
        }
        connectCard.addView(rememberBox, theme.margin(4, 0, 0, 12))
        val connectButton = theme.button("连接并读取设备", true)
        connectButton.setOnClickListener {
            main.connect(urlInput.text.toString(), tokenInput.text.toString(), rememberBox.isChecked)
        }
        connectCard.addView(connectButton, theme.margin(0, 0, 0, 10))
        statusLabel = theme.label("选填：填入 HA 地址和令牌后，局域网设备也会出现在设备页。", 12, theme.muted)
        connectCard.addView(statusLabel)
        inner.addView(connectCard, theme.margin(0, 0, 0, 12))

        // ---------- 本地数据 ----------
        val dataCard = theme.card()
        dataCard.addView(theme.label("本地数据", 16, theme.text, true), theme.margin(0, 0, 0, 6))
        dataCard.addView(theme.label("设备状态、房间和常用会缓存到本机，断网时首页仍可查看。", 12, theme.muted), theme.margin(0, 0, 0, 8))
        cacheLabel = theme.label("", 12, theme.muted)
        dataCard.addView(cacheLabel, theme.margin(0, 0, 0, 10))
        val clearCacheBtn = theme.button("清除本地缓存", false)
        clearCacheBtn.setOnClickListener {
            main.store.clearCache()
            refreshInfo()
            setStatus("已清除本地缓存。")
        }
        dataCard.addView(clearCacheBtn)
        inner.addView(dataCard, theme.margin(0, 0, 0, 12))

        // ---------- 安全 ----------
        val secureCard = theme.card()
        secureCard.addView(theme.label("安全", 16, theme.text, true), theme.margin(0, 0, 0, 6))
        secureCard.addView(
            theme.label("HA 令牌与米家登录态（含密码，如勾选记住）均用 Android Keystore（AES-256-GCM）加密保存在本机，不上传任何服务器。", 12, theme.muted),
            theme.margin(0, 0, 0, 10)
        )
        val clearTokenBtn = theme.button("清除已记住的 HA 令牌", false)
        clearTokenBtn.setOnClickListener {
            main.store.clearRemember()
            rememberBox.isChecked = false
            setStatus("已清除本机保存的 HA 令牌。")
        }
        secureCard.addView(clearTokenBtn)
        inner.addView(secureCard, theme.margin(0, 0, 0, 12))

        // ---------- 关于 ----------
        val aboutCard = theme.card()
        aboutCard.addView(theme.label("关于", 16, theme.text, true), theme.margin(0, 0, 0, 6))
        aboutCard.addView(
            theme.label(
                "米家控制台 v${appVersion()} · 直连小米云控制米家设备（社区协议实现，仅供个人自用），" +
                    "也可选填 Home Assistant 接管局域网设备。设备状态与房间信息缓存到本机，断网时仍显示最近一次状态。",
                12, theme.muted
            )
        )
        inner.addView(aboutCard)
    }

    // ---------- 米家账号卡片 ----------

    private fun buildMiCard(): LinearLayout {
        val card = theme.card()
        card.addView(theme.label("米家账号", 16, theme.text, true), theme.margin(0, 0, 0, 4))
        card.addView(
            theme.label("登录小米账号后，米家云端设备会出现在设备页。仅自用；凭据加密保存在本机。", 12, theme.muted),
            theme.margin(0, 0, 0, 10)
        )

        // 区域
        card.addView(theme.label("服务器区域", 13, theme.muted, true), theme.margin(0, 0, 0, 6))
        val regionScroll = HorizontalScrollView(main).apply { isHorizontalScrollBarEnabled = false }
        val regionRow = LinearLayout(main).apply { orientation = LinearLayout.HORIZONTAL }
        val regions = listOf("cn" to "大陆", "sg" to "新加坡", "us" to "美国", "de" to "德国", "tw" to "台湾", "ru" to "俄罗斯", "i2" to "印度")
        fun renderRegions() {
            regionRow.removeAllViews()
            regions.forEach { (code, label) ->
                val chip = TextView(main).apply {
                    text = label
                    textSize = 12f
                    setPadding(theme.dp(14), theme.dp(7), theme.dp(14), theme.dp(7))
                    val selected = miRegion == code
                    background = theme.rounded(if (selected) theme.accent else theme.surfaceSoft, 18f)
                    setTextColor(if (selected) theme.onAccent else theme.muted)
                    if (selected) setTypeface(typeface, Typeface.BOLD)
                    setOnClickListener {
                        miRegion = code
                        renderRegions()
                    }
                }
                regionRow.addView(
                    chip,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, theme.dp(8), 0) }
                )
            }
        }
        renderRegions()
        regionScroll.addView(regionRow)
        card.addView(regionScroll, theme.margin(0, 0, 0, 10))

        miAccountInput.setText(main.store.loadMiAccount())
        card.addView(miAccountInput, theme.margin(0, 0, 0, 10))
        card.addView(miPasswordInput, theme.margin(0, 0, 0, 6))
        miRememberBox = CheckBox(main).apply {
            text = "记住密码与登录态（Keystore 加密保存在本机）"
            textSize = 13f
            setTextColor(theme.muted)
            buttonTintList = android.content.res.ColorStateList.valueOf(theme.accent)
            isChecked = main.store.loadMiRemember()
        }
        card.addView(miRememberBox, theme.margin(4, 0, 0, 12))

        // 验证码（默认隐藏）
        miCaptchaRow = LinearLayout(main).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        miCaptchaImage = ImageView(main).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
        }
        miCaptchaRow.addView(
            miCaptchaImage,
            LinearLayout.LayoutParams(theme.dp(160), theme.dp(64)).apply { setMargins(0, 0, 0, theme.dp(8)) }
        )
        miCaptchaInput = theme.input("输入上图中的验证码", false)
        miCaptchaRow.addView(miCaptchaInput, theme.margin(0, 0, 0, 8))
        val captchaBtn = theme.button("提交验证码并继续登录", true)
        captchaBtn.setOnClickListener { main.miConnectCaptcha(miCaptchaInput.text.toString().trim()) }
        miCaptchaRow.addView(captchaBtn, theme.margin(0, 0, 0, 4))
        card.addView(miCaptchaRow, theme.margin(0, 0, 0, 10))

        val loginButton = theme.button("登录小米云", true)
        loginButton.setOnClickListener {
            main.miConnect(miAccountInput.text.toString().trim(), miPasswordInput.text.toString(), miRegion, miRememberBox.isChecked)
        }
        card.addView(loginButton, theme.margin(0, 0, 0, 10))

        miLogoutButton = LinearLayout(main).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(theme.dp(4), theme.dp(6), theme.dp(4), theme.dp(6))
        }
        val logoutText = theme.label("退出小米账号", 13, theme.danger, true)
        miLogoutButton.addView(logoutText)
        miLogoutButton.setOnClickListener { main.miLogout() }
        card.addView(miLogoutButton, theme.margin(0, 0, 0, 6))

        miStatusLabel = theme.label(main.miStatusText(), 12, theme.muted)
        card.addView(miStatusLabel)
        return card
    }

    fun setMiStatus(text: String) {
        miStatusLabel.text = text
    }

    fun showMiCaptcha(message: String) {
        val bytes = main.miCaptchaImage()
        if (bytes == null) {
            setMiStatus("需要验证码但获取失败，请重试。")
            return
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        if (bmp != null) miCaptchaImage.setImageBitmap(bmp)
        miCaptchaInput.setText("")
        miCaptchaRow.visibility = View.VISIBLE
        setMiStatus("$message，输入后点下方按钮继续。")
    }

    fun hideMiCaptcha() {
        miCaptchaRow.visibility = View.GONE
    }

    /** 二次验证：引导用户在浏览器完成验证后回来重试 */
    fun showMiVerify(url: String, message: String) {
        val text = if (url.isNotBlank())
            "$message\n\n请用浏览器打开下面的链接完成验证，然后回来点「已完成，重试」：\n$url"
        else "$message\n\n完成验证后重试登录。"
        AlertDialog.Builder(main)
            .setTitle("小米账号二次验证")
            .setMessage(text)
            .setPositiveButton("复制链接") { d, _ ->
                if (url.isNotBlank()) {
                    val cm = main.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("mi-verify", url))
                    main.showToast("链接已复制")
                }
                d.dismiss()
            }
            .setNeutralButton("已完成，重试") { d, _ ->
                d.dismiss()
                main.miRetryLogin()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    fun refreshMiCard() {
        miStatusLabel.text = main.miStatusText()
        miLogoutButton.visibility = if (main.miStatus == MiStatus.ONLINE) View.VISIBLE else View.GONE
    }

    // ---------- HA 侧 ----------

    fun refreshInfo() {
        statusLabel.text = when (main.status) {
            MainActivity.Status.DISCONNECTED -> "选填：填入 HA 地址和长期访问令牌后，局域网设备也会出现在设备页。"
            MainActivity.Status.CONNECTING -> "正在连接 Home Assistant…"
            MainActivity.Status.ONLINE -> main.statusText()
            MainActivity.Status.OFFLINE_CACHE -> "离线中，显示 ${main.statusExtra} 的缓存，连接后自动同步。"
            MainActivity.Status.ERROR -> "连接失败：${main.statusExtra}"
        }
        val cached = main.store.loadCache()
        cacheLabel.text = if (cached != null && cached.entities.isNotEmpty())
            "最近缓存：${cached.timeLabel} · ${cached.entities.size} 台设备"
        else "暂无本地缓存。"
        refreshMiCard()
    }

    fun setStatus(text: String) {
        statusLabel.text = text
    }

    private fun appVersion(): String = try {
        main.packageManager.getPackageInfo(main.packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }
}
