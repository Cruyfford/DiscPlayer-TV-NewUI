package com.cruyfford.discplayer

import android.content.Context
import android.view.Gravity
import android.view.View
import java.util.Locale

/**
 * App language: Arabic (default) or English, chosen in Settings ("ar", "en" or "system" = follow the TV).
 * Texts are written in place as L.s("عربي", "English"). Internal values (track languages, stored
 * choices) stay Arabic; [lang] turns them into English only for display.
 */
object L {
    @Volatile var en = false
        private set
    /** Bumped when the language changes so open screens can rebuild themselves. */
    @Volatile var version = 0
        private set

    fun mode(c: Context) = c.getSharedPreferences("player", 0).getString("app_lang", "ar") ?: "ar"

    fun init(c: Context) {
        en = when (mode(c)) {
            "en" -> true
            "system" -> Locale.getDefault().language != "ar"
            else -> false
        }
    }

    fun set(c: Context, mode: String) {
        c.getSharedPreferences("player", 0).edit().putString("app_lang", mode).apply()
        val was = en
        init(c)
        if (was != en) version++
    }

    fun s(ar: String, en: String) = if (this.en) en else ar

    /** Layout direction for whole screens. */
    val dir get() = if (en) View.LAYOUT_DIRECTION_LTR else View.LAYOUT_DIRECTION_RTL
    val textDir get() = if (en) View.TEXT_DIRECTION_LTR else View.TEXT_DIRECTION_RTL
    /** Where a line of text "starts" on screens laid out with absolute positions. */
    val startG get() = if (en) Gravity.LEFT else Gravity.RIGHT

    private val words = linkedMapOf(
        "الإنجليزية" to "English", "العربية" to "Arabic", "الفرنسية" to "French", "الإسبانية" to "Spanish",
        "الألمانية" to "German", "الإيطالية" to "Italian", "اليابانية" to "Japanese", "الصينية" to "Chinese",
        "الكورية" to "Korean", "الروسية" to "Russian", "البرتغالية" to "Portuguese", "التركية" to "Turkish",
        "الهندية" to "Hindi", "الهولندية" to "Dutch", "السويدية" to "Swedish", "الدنماركية" to "Danish",
        "النرويجية" to "Norwegian", "الفنلندية" to "Finnish", "البولندية" to "Polish", "التشيكية" to "Czech",
        "المجرية" to "Hungarian", "اليونانية" to "Greek", "العبرية" to "Hebrew", "التايلاندية" to "Thai",
        "الإندونيسية" to "Indonesian", "الماليزية" to "Malay", "الفارسية" to "Persian", "الأردية" to "Urdu",
        "الأوكرانية" to "Ukrainian", "الرومانية" to "Romanian", "البلغارية" to "Bulgarian", "الكرواتية" to "Croatian",
        "الآيسلندية" to "Icelandic", "الكتالونية" to "Catalan", "الفيتنامية" to "Vietnamese", "غير محدد" to "Unknown",
        "ستيريو" to "Stereo", "أحادي" to "Mono", "إيقاف" to "Off", "المحمّلة" to "Downloaded", "الأصلية" to "Original",
        "صوت" to "Audio", "ترجمة" to "Subtitle", "الحلقة" to "Episode", "عنوان" to "Title", "المقطع" to "Track",
        "الفيلم الرئيسي" to "Main movie", "تشغيل الكل" to "Play all", "بدون ترجمة" to "No subtitles",
    )

    /** Track / language names (stored in Arabic) shown in the current language. */
    fun lang(s: String): String {
        if (!en) return s
        var r = s
        for ((a, e) in words) r = r.replace(a, e)
        return r.replace('،', ',')
    }
}
