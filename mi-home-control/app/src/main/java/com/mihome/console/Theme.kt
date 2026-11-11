package com.mihome.console

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 双主题（浅色米家风 / 深色墨绿）+ 全部 UI 助手。
 * 跟随系统夜间模式，Activity 重建时自动切换。
 */
class Theme(private val activity: Activity) {
    private val density = activity.resources.displayMetrics.density

    val isDark: Boolean =
        (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    val bg = if (isDark) Color.rgb(11, 18, 23) else Color.rgb(244, 246, 249)
    val surface = if (isDark) Color.rgb(22, 34, 41) else Color.WHITE
    val surfaceSoft = if (isDark) Color.rgb(28, 42, 49) else Color.rgb(234, 238, 243)
    val text = if (isDark) Color.rgb(233, 243, 240) else Color.rgb(23, 28, 34)
    val muted = if (isDark) Color.rgb(138, 160, 157) else Color.rgb(122, 133, 144)
    val accent = if (isDark) Color.rgb(113, 235, 198) else Color.rgb(43, 105, 245)
    val onAccent = if (isDark) Color.rgb(9, 31, 27) else Color.WHITE
    val accentSoft = if (isDark) Color.argb(36, 113, 235, 198) else Color.argb(24, 43, 105, 245)
    val tileOn = if (isDark) Color.rgb(24, 44, 46) else Color.rgb(227, 237, 255)
    val tileOff = surface
    val iconOff = if (isDark) Color.rgb(104, 124, 122) else Color.rgb(170, 178, 188)
    val field = if (isDark) Color.rgb(34, 49, 56) else Color.rgb(238, 241, 246)
    val ok = if (isDark) Color.rgb(88, 214, 141) else Color.rgb(31, 160, 91)
    val warn = if (isDark) Color.rgb(255, 196, 107) else Color.rgb(226, 138, 22)
    val danger = if (isDark) Color.rgb(255, 107, 110) else Color.rgb(219, 68, 73)
    val warnSoft = if (isDark) Color.argb(36, 255, 196, 107) else Color.argb(26, 226, 138, 22)
    val dangerSoft = if (isDark) Color.argb(36, 255, 107, 110) else Color.argb(24, 219, 68, 73)
    val okSoft = if (isDark) Color.argb(36, 88, 214, 141) else Color.argb(24, 31, 160, 91)
    val divider = if (isDark) Color.argb(26, 255, 255, 255) else Color.argb(22, 16, 24, 32)
    val navBg = if (isDark) Color.rgb(14, 23, 28) else Color.WHITE
    val dim = Color.argb(150, 0, 0, 0)

    fun dp(value: Int): Int = (value * density).toInt()
    fun dpf(value: Float): Float = value * density

    fun rounded(color: Int, radiusDp: Float): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dpf(radiusDp)
    }

    fun outlined(bgColor: Int, strokeColor: Int, strokeDp: Float, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = dpf(radiusDp)
            setStroke(dp(1), strokeColor)
        }

    fun cardBg(): GradientDrawable =
        if (isDark) rounded(surface, 18f) else outlined(Color.WHITE, divider, 1f, 18f)

    fun circle(color: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        shape = GradientDrawable.OVAL
    }

    fun card(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(16))
        background = cardBg()
    }

    fun label(value: String, size: Int, color: Int, bold: Boolean = false): TextView =
        TextView(activity).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    fun icon(resId: Int, tint: Int, sizeDp: Int = 22): ImageView = ImageView(activity).apply {
        setImageResource(resId)
        setColorFilter(tint)
        scaleType = ImageView.ScaleType.FIT_CENTER
    }

    fun iconCircle(resId: Int, tint: Int, bgColor: Int, sizeDp: Int = 40, iconDp: Int = 21): FrameLayout {
        val frame = FrameLayout(activity)
        frame.background = circle(bgColor)
        frame.addView(icon(resId, tint, iconDp), FrameLayout.LayoutParams(dp(iconDp), dp(iconDp), Gravity.CENTER))
        return frame
    }

    fun button(title: String, primary: Boolean): Button = Button(activity).apply {
        text = title
        textSize = 14f
        isAllCaps = false
        setTextColor(if (primary) onAccent else this@Theme.text)
        background = rounded(if (primary) accent else surfaceSoft, 12f)
        stateListAnimator = null
    }

    fun input(hintText: String, password: Boolean): EditText = EditText(activity).apply {
        hint = hintText
        setHintTextColor(muted)
        setTextColor(this@Theme.text)
        textSize = 14f
        setSingleLine(true)
        inputType = if (password)
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        else
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = rounded(field, 12f)
    }

    fun margin(left: Int, top: Int, right: Int, bottom: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(dp(left), dp(top), dp(right), dp(bottom)) }

    /** domain → 图标资源 */
    fun iconRes(domain: String): Int = when (domain) {
        "light" -> R.drawable.ic_light
        "switch" -> R.drawable.ic_switch
        "input_boolean" -> R.drawable.ic_toggle
        "fan" -> R.drawable.ic_fan
        "climate" -> R.drawable.ic_thermostat
        "cover" -> R.drawable.ic_cover
        "vacuum" -> R.drawable.ic_vacuum
        "lock" -> R.drawable.ic_lock
        "media_player" -> R.drawable.ic_media
        "scene" -> R.drawable.ic_scene
        "script" -> R.drawable.ic_script
        "automation" -> R.drawable.ic_bolt
        "button" -> R.drawable.ic_button
        "weather" -> R.drawable.ic_weather
        else -> R.drawable.ic_home
    }

    /** 开启状态的图标着色（米家风：开 = 彩色，关 = 灰） */
    fun iconTint(active: Boolean): Int = if (active) accent else iconOff

    /** 图标圆底颜色 */
    fun iconBg(active: Boolean): Int = if (active) accentSoft else surfaceSoft
}
