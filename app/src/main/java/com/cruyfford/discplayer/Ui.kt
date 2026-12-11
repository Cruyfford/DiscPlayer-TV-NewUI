package com.cruyfford.discplayer

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/** Formats with Western digits whatever the device language is. */
fun String.f(vararg a: Any?): String = String.format(java.util.Locale.US, this, *a)

/**
 * Cinematic dark design system: near-black grounds, one amber accent, IBM Plex Sans Arabic.
 * Every screen takes its colours, type and focus ring from here.
 */
object Ui {
    const val BG_TOP = 0xFF0B0D12.toInt()
    const val BG_BOTTOM = 0xFF11141B.toInt()
    const val ACCENT = 0xFFF5B83D.toInt()
    const val ACCENT_BRIGHT = 0xFFFFC95A.toInt()
    /** Kept for older call sites: the accent fill of a primary control. */
    const val ACCENT_DARK = 0xFFF5B83D.toInt()
    /** Text and icons drawn on the amber accent. */
    const val ON_ACCENT = 0xFF1A1300.toInt()
    const val CARD = 0xFF151922.toInt()
    const val CARD_FOCUS = 0xFF1D2230.toInt()
    const val GLASS = 0x1FFFFFFF
    const val GLASS_FOCUS = 0x38FFFFFF
    const val LINE = 0x29FFFFFF
    const val TEXT = 0xFFF4F5F7.toInt()
    const val TEXT_SOFT = 0xFFC9CEDA.toInt()
    const val SUB = 0xFFA3A9B8.toInt()
    const val GOLD = 0xFFF5B83D.toInt()
    const val GREEN = 0xFF6FE0A4.toInt()

    fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()

    private var regularFace: Typeface? = null
    private var boldFace: Typeface? = null

    /** IBM Plex Sans Arabic (Arabic + Latin), bundled in res/font; falls back to the system font. */
    fun font(c: Context, bold: Boolean): Typeface {
        if (regularFace == null) {
            regularFace = runCatching { androidx.core.content.res.ResourcesCompat.getFont(c.applicationContext, R.font.plex_arabic_regular) }.getOrNull() ?: Typeface.DEFAULT
            boldFace = runCatching { androidx.core.content.res.ResourcesCompat.getFont(c.applicationContext, R.font.plex_arabic_bold) }.getOrNull() ?: Typeface.DEFAULT_BOLD
        }
        return (if (bold) boldFace else regularFace) ?: Typeface.DEFAULT
    }

    fun rounded(c: Context, color: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 0) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(c, radiusDp).toFloat()
            if (strokeDp > 0) setStroke(dp(c, strokeDp), strokeColor)
        }

    /** Background that lights up with an amber ring and grows a little when focused with the remote. */
    fun focusStyle(v: View, normal: Int, focused: Int, radiusDp: Int = 18) {
        val c = v.context
        v.background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), rounded(c, focused, radiusDp, ACCENT, 3))
            addState(intArrayOf(android.R.attr.state_pressed), rounded(c, focused, radiusDp, ACCENT, 3))
            addState(intArrayOf(), rounded(c, normal, radiusDp))
        }
        v.isFocusable = true
        v.isClickable = true
        v.setOnFocusChangeListener { view, has ->
            view.animate().scaleX(if (has) 1.05f else 1f).scaleY(if (has) 1.05f else 1f).setDuration(140).start()
            view.elevation = if (has) dp(c, 8).toFloat() else 0f
        }
    }

    fun text(c: Context, s: String, sizeSp: Float, color: Int = TEXT, bold: Boolean = false) =
        TextView(c).apply {
            text = s
            textSize = sizeSp
            setTextColor(color)
            typeface = font(c, bold)
            textDirection = L.textDir
        }

    fun button(c: Context, label: String, primary: Boolean, onClick: () -> Unit) =
        TextView(c).apply {
            text = label
            textSize = 18f
            setTextColor(if (primary) ON_ACCENT else TEXT)
            typeface = font(c, true)
            gravity = Gravity.CENTER
            setPadding(dp(c, 28), dp(c, 14), dp(c, 28), dp(c, 14))
            focusStyle(this, if (primary) ACCENT else GLASS, if (primary) ACCENT_BRIGHT else CARD_FOCUS, 14)
            setOnClickListener { onClick() }
        }

    /** A small rounded label: disc type, drive name, file format. */
    fun chip(c: Context, s: String, bg: Int = GLASS, color: Int = TEXT, sizeSp: Float = 13f) =
        text(c, s, sizeSp, color, true).apply {
            setPadding(dp(c, 14), dp(c, 6), dp(c, 14), dp(c, 6))
            background = rounded(c, bg, 999)
            gravity = Gravity.CENTER
        }

    /** Drops emoji/symbol decorations ("📁  الفلاشة" → "الفلاشة"); a label that is only a symbol stays as is. */
    fun clean(label: String): String {
        val parts = label.split(Regex("\\s{2,}")).filter { p -> p.any { it.isLetterOrDigit() } }
        return if (parts.isEmpty()) label else parts.joinToString("  ")
    }

    fun formatTime(ms: Long): String {
        if (ms <= 0) return "--:--"
        val s = ms / 1000
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".f(h, m, sec) else "%02d:%02d".f(m, sec)
    }

    /** Edge-to-edge: hide the status and navigation bars. */
    @Suppress("DEPRECATION")
    fun fullscreen(w: android.view.Window) {
        w.addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
        w.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
    }

    fun row(c: Context) = LinearLayout(c).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
}
