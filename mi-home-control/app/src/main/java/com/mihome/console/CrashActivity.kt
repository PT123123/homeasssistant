package com.mihome.console

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File

/**
 * 崩溃报告页：App 上次异常退出时，本次启动先进入这里展示堆栈，
 * 复制发出去后点“清除并继续使用”回到主界面。文件不存在则直接进主界面。
 */
class CrashActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val theme = Theme(this)
        val file = File(filesDir, FILE_NAME)
        val report = if (file.exists()) runCatching { file.readText() }.getOrNull().orEmpty() else ""

        if (report.isBlank()) {
            goMain()
            return
        }

        val root = ScrollView(this).apply { setBackgroundColor(theme.bg) }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(theme.dp(20), theme.dp(24), theme.dp(20), theme.dp(24))
        }
        inner.addView(theme.label("上次崩溃报告", 20, theme.text, true), theme.margin(0, 0, 0, 4))
        inner.addView(theme.label("App 上次异常退出。请点「复制崩溃信息」后粘贴发给开发者，便于修复。", 13, theme.muted), theme.margin(0, 0, 0, 14))
        inner.addView(
            TextView(this).apply {
                text = report
                textSize = 11f
                setTextColor(theme.text)
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
            },
            theme.margin(0, 0, 0, 16)
        )
        val copy = theme.button("复制崩溃信息", true)
        copy.setOnClickListener {
            val manager = getSystemService(ClipboardManager::class.java)
            manager.setPrimaryClip(ClipData.newPlainText("crash", report))
            Toast.makeText(this, "已复制，请粘贴发送", Toast.LENGTH_SHORT).show()
        }
        inner.addView(copy, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, theme.dp(46)))
        val proceed = theme.button("清除并继续使用", false)
        proceed.setOnClickListener {
            file.delete()
            goMain()
        }
        inner.addView(
            proceed,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, theme.dp(46)).apply { setMargins(0, theme.dp(10), 0, 0) }
        )
        root.addView(inner)
        setContentView(root)
    }

    private fun goMain() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    companion object {
        const val FILE_NAME = "crash_last.txt"
    }
}
