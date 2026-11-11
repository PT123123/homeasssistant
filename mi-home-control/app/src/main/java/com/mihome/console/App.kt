package com.mihome.console

import android.app.Application
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃采集：任何未捕获异常先写入应用私有目录，再交给系统默认处理（照常弹出“已停止运行”）。
 * 下次启动由 CrashActivity 展示报告，手机不连电脑也能把崩溃信息发出来。
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val trace = StringWriter().also { throwable.printStackTrace(PrintWriter(it)) }.toString()
                val version = try {
                    packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
                } catch (e: Exception) {
                    "?"
                }
                File(filesDir, CrashActivity.FILE_NAME).writeText(
                    buildString {
                        appendLine("时间: ${SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(Date())}")
                        appendLine("设备: ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                        appendLine("版本: $version")
                        appendLine("线程: ${thread.name}")
                        appendLine()
                        append(trace)
                    }
                )
            } catch (e: Exception) {
                // 落盘失败不影响系统崩溃流程
            }
            previous?.uncaughtException(thread, throwable)
        }
    }
}
