package com.cruyfford.discplayer

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File

/** Full-screen settings for the whole app, made for the TV remote. */
class SettingsActivity : Activity() {

    private lateinit var list: LinearLayout
    private val player by lazy { getSharedPreferences("player", 0) }
    private val artwork by lazy { getSharedPreferences("artwork", 0) }

    private fun dp(v: Int) = Ui.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ui.fullscreen(window)
        val c = this
        val root = FrameLayout(c).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Ui.BG_TOP, Ui.BG_BOTTOM))
            layoutDirection = L.dir
        }
        val column = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        val head = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(Ui.text(c, L.s("الإعدادات", "Settings"), 32f, bold = true))
        column.addView(head, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        column.addView(Ui.text(c, L.s("اختر أي خيار بزر OK في الريموت. رجوع: إغلاق", "Press OK on the remote to change an option. Back: close"), 15f, Ui.SUB),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) })
        val scroll = ScrollView(c).apply { isVerticalScrollBarEnabled = false; clipChildren = false; clipToPadding = false; isFillViewport = true }
        list = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false; clipToPadding = false
            setPadding(dp(14), dp(8), dp(14), dp(40))
        }
        scroll.addView(list)
        column.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        root.addView(column, FrameLayout.LayoutParams(dp(980).coerceAtMost(resources.displayMetrics.widthPixels - dp(80)), MATCH_PARENT, Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(36)
        })
        setContentView(root)
        render()
        list.post { firstRow()?.requestFocus() }
        Snap.schedule(this)
    }

    override fun onResume() {
        super.onResume()
        if (::list.isInitialized) render(keepFocus = true)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) Ui.fullscreen(window)
    }

    private fun firstRow(): View? = (0 until list.childCount).map { list.getChildAt(it) }.firstOrNull { it.isFocusable }

    // ---------------------------------------------------------------- rows

    private fun section(name: String) {
        list.addView(Ui.text(this, name, 16f, Ui.ACCENT, true).apply { setPadding(dp(10), dp(22), dp(10), dp(8)) },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun row(label: String, value: String, hint: String? = null, onClick: () -> Unit) {
        val c = this
        val r = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(14), dp(22), dp(14))
            isFocusable = true
            isClickable = true
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), Ui.rounded(c, Ui.CARD_FOCUS, 14, Ui.ACCENT, 3))
                addState(intArrayOf(), Ui.rounded(c, Ui.CARD, 14))
            }
            setOnFocusChangeListener { v, has ->
                v.animate().scaleX(if (has) 1.02f else 1f).scaleY(if (has) 1.02f else 1f).setDuration(120).start()
                v.elevation = if (has) dp(8).toFloat() else 0f
            }
            setOnClickListener { onClick() }
        }
        val texts = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(Ui.text(c, label, 20f, Ui.TEXT, true))
        if (hint != null) texts.addView(Ui.text(c, hint, 14f, Ui.SUB))
        r.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        r.addView(Ui.text(c, value, 18f, Ui.ACCENT, true).apply { setPadding(dp(16), 0, dp(10), 0) })
        r.addView(Ui.text(c, L.s("‹", "›"), 24f, Ui.SUB))
        list.addView(r, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
    }

    private fun choice(label: String, options: List<String>, current: Int, hint: String? = null, set: (Int) -> Unit) {
        row(label, options.getOrElse(current) { options.first() }, hint) {
            AlertDialog.Builder(this, R.style.DialogTheme)
                .setTitle(label)
                .setSingleChoiceItems(options.toTypedArray(), current) { d, i -> set(i); d.dismiss(); render(keepFocus = true) }
                .setNegativeButton(L.s("إلغاء", "Cancel"), null).show()
        }
    }

    private fun toggle(label: String, on: Boolean, hint: String? = null, set: (Boolean) -> Unit) =
        row(label, if (on) L.s("تشغيل ✓", "On ✓") else L.s("إيقاف", "Off"), hint) { set(!on); render(keepFocus = true) }

    private fun render(keepFocus: Boolean = false) {
        val focused = if (keepFocus) list.findFocus()?.let { f -> (0 until list.childCount).firstOrNull { list.getChildAt(it) === f } } else null
        list.removeAllViews()

        section(L.s("الواجهة", "Interface"))
        val modes = listOf("ar", "en", "system")
        choice("لغة البرنامج · App language", listOf("العربية", "English", L.s("مثل التلفزيون", "Same as TV")),
            modes.indexOf(L.mode(this)).coerceAtLeast(0)) {
            val before = L.en
            L.set(this, modes[it])
            if (before != L.en) { recreate(); return@choice }
        }
        val savers = listOf(0, 3, 5, 10, 15)
        choice(L.s("شاشة التوقف", "Screensaver"), savers.map { if (it == 0) L.s("إيقاف", "Off") else L.s("بعد $it دقائق", "After $it minutes") }, savers.indexOf(AppPrefs.saverMinutes(this)).coerceAtLeast(1)) {
            player.edit().putInt("saver_min", savers[it]).apply()
        }


        section(L.s("التشغيل", "Playback"))
        val subs = listOf("العربية", "الإنجليزية", "إيقاف")
        choice(L.s("لغة الترجمة الافتراضية", "Default subtitles"), subs.map { L.lang(it) }, subs.indexOf(AppPrefs.defaultSubs(this)).coerceAtLeast(0)) {
            player.edit().putString("def_sub", subs[it]).apply()
        }
        val audio = listOf("العربية", "الأصلية")
        choice(L.s("لغة الصوت المفضّلة", "Preferred audio"), listOf(L.s("العربية إذا موجودة", "Arabic when available"), L.s("الصوت الأصلي للفيلم", "Original audio")), audio.indexOf(AppPrefs.defaultAudio(this)).coerceAtLeast(0)) {
            player.edit().putString("def_audio", audio[it]).apply()
        }
        choice(L.s("عند الضغط على «تشغيل»", "When pressing “Play”"), listOf(L.s("يكمّل من وين وقفت", "Resume where I stopped"), L.s("يبدأ من الأول", "Start from the beginning")), if (AppPrefs.autoResume(this)) 0 else 1) {
            player.edit().putBoolean("auto_resume", it == 0).apply()
        }
        toggle(L.s("تشغيل الحلقة التالية تلقائياً", "Auto-play next episode"), AppPrefs.autoNext(this), L.s("عدّ تنازلي 10 ثواني قبل نهاية الحلقة", "10-second countdown before the episode ends")) {
            player.edit().putBoolean("auto_next", it).apply()
        }
        toggle(L.s("زر «تخطي المقدمة»", "“Skip intro” button"), AppPrefs.skipIntro(this)) { player.edit().putBoolean("skip_intro", it).apply() }
        val steps = listOf(5, 10, 15, 30)
        choice(L.s("قفزة زر يمين / يسار", "Left / right jump"), steps.map { L.s("$it ثواني", "$it seconds") }, steps.indexOf(AppPrefs.seekStep(this)).coerceAtLeast(1)) {
            player.edit().putInt("seek_step", steps[it]).apply()
        }

        section(L.s("الصوت", "Audio"))
        toggle(L.s("الوضع الليلي", "Night mode"), player.getBoolean("night", false), L.s("يخفض الانفجارات ويوضّح الحوار", "Softer explosions, clearer dialogue")) { player.edit().putBoolean("night", it).apply() }
        val vols = listOf(100, 150, 200)
        choice(L.s("مستوى الصوت", "Volume"), listOf(L.s("عادي", "Normal"), L.s("تعزيز", "Boost"), L.s("أقصى تعزيز", "Max boost")), vols.indexOf(player.getInt("volume", 100)).coerceAtLeast(0)) {
            player.edit().putInt("volume", vols[it]).apply()
        }

        section(L.s("الصورة", "Picture"))
        choice(L.s("أبعاد الصورة", "Aspect ratio"), listOf(L.s("تلقائي", "Automatic"), L.s("ملء الشاشة", "Fill screen"), "16:9", "4:3"), player.getInt("aspect", 0)) { player.edit().putInt("aspect", it).apply() }
        choice(L.s("إزالة الخطوط المتعرجة", "Deinterlace"), listOf(L.s("تلقائي", "Automatic"), L.s("إيقاف", "Off"), L.s("جودة عالية", "High quality")), player.getInt("deint", 0)) { player.edit().putInt("deint", it).apply() }
        choice(L.s("حدة الصورة", "Sharpness"), listOf(L.s("إيقاف", "Off"), L.s("خفيفة", "Light"), L.s("قوية", "Strong")), player.getInt("sharp", 0)) { player.edit().putInt("sharp", it).apply() }
        toggle(L.s("ألوان أقوى", "Richer colours"), player.getBoolean("color", false)) { player.edit().putBoolean("color", it).apply() }

        section(L.s("شكل الترجمة", "Subtitle style"))
        choice(L.s("الحجم", "Size"), listOf(L.s("صغير", "Small"), L.s("عادي", "Normal"), L.s("كبير", "Large"), L.s("كبير جداً", "Extra large")), player.getInt("sub_size", 1), L.s("للترجمات النصية (المحمّلة أو من الفلاشة)", "For text subtitles (downloaded or from USB)")) {
            player.edit().putInt("sub_size", it).apply()
        }
        choice(L.s("اللون", "Colour"), listOf(L.s("أبيض", "White"), L.s("أصفر", "Yellow"), L.s("سماوي", "Cyan")), player.getInt("sub_color", 0)) { player.edit().putInt("sub_color", it).apply() }
        choice(L.s("الخلفية", "Background"), listOf(L.s("حدود سوداء", "Black outline"), L.s("شريط داكن خلف الكلام", "Dark box behind the text")), if (player.getBoolean("sub_bg", false)) 1 else 0) {
            player.edit().putBoolean("sub_bg", it == 1).apply()
        }
        toggle(L.s("خط عريض", "Bold text"), player.getBoolean("sub_bold", true)) { player.edit().putBoolean("sub_bold", it).apply() }

        section(L.s("الفلاشة وملفات الجهاز", "USB & TV files"))
        row(L.s("تصفّح الفلاشة وشغّل الأفلام", "Browse USB and play movies"), "📁", L.s("كل الصيغ: MKV، MP4، AVI، ISO، VIDEO_TS، MP3، FLAC…", "All formats: MKV, MP4, AVI, ISO, VIDEO_TS, MP3, FLAC…")) {
            startActivity(Intent(this, FileBrowserActivity::class.java))
        }
        if (Build.VERSION.SDK_INT >= 30) {
            val all = Environment.isExternalStorageManager()
            row(L.s("الوصول لكل الملفات", "Access to all files"), if (all) L.s("مسموح ✓", "Allowed ✓") else L.s("غير مسموح", "Not allowed"), L.s("مطلوب لملفات ISO والترجمات وكل الصيغ", "Needed for ISO files, subtitles and every format")) { FileBrowserActivity.askAllFiles(this) }
        }

        section(L.s("الإنترنت", "Internet"))
        val osKey = artwork.getString("opensubtitles", "").orEmpty()
        row(L.s("مفتاح OpenSubtitles.com", "OpenSubtitles.com key"), when {
            osKey.isNotBlank() -> L.s("مضاف ✓", "Added ✓")
            BuildConfig.OPENSUBTITLES_KEY.isNotBlank() -> L.s("مدمج ✓", "Built in ✓")
            else -> L.s("غير مضاف", "Not added")
        }, L.s("لتحميل الترجمات من داخل البرنامج", "For downloading subtitles inside the app")) { editKey("opensubtitles", L.s("مفتاح OpenSubtitles.com (اتركه فاضي للمفتاح المدمج)", "OpenSubtitles.com key (leave empty for the built-in key)")) }
        row(L.s("مفتاح صور TMDB", "TMDB artwork key"), if (artwork.getString("tmdb", "").isNullOrBlank()) L.s("غير مضاف", "Not added") else L.s("مضاف ✓", "Added ✓"), L.s("اختياري: صور وخلفيات أدق", "Optional: better posters and backdrops")) {
            editKey("tmdb", L.s("مفتاح TMDB API v3 (اختياري)", "TMDB API v3 key (optional)"))
        }

        section(L.s("التخزين والسجل", "Storage & history"))
        val cacheMb = (cacheDir.listFiles()?.filter { it.name.startsWith("poster_") }?.sumOf { it.length() } ?: 0) / 1e6
        row(L.s("مسح صور الأفلام المؤقتة", "Clear cached artwork"), "%.1f MB".f(cacheMb)) {
            cacheDir.listFiles()?.filter { it.name.startsWith("poster_") }?.forEach { it.delete() }; toast(L.s("تم المسح", "Cleared")); render(true)
        }
        val subFiles = File(filesDir, "subs").listFiles()?.size ?: 0
        row(L.s("مسح الترجمات المحمّلة", "Clear downloaded subtitles"), L.s("$subFiles ملف", "$subFiles files")) {
            File(filesDir, "subs").deleteRecursively(); getSharedPreferences("subs", 0).edit().clear().apply(); toast(L.s("تم المسح", "Cleared")); render(true)
        }
        row(L.s("مسح نقاط المتابعة", "Clear resume points"), "${getSharedPreferences("resume", 0).all.size}") {
            getSharedPreferences("resume", 0).edit().clear().apply(); toast(L.s("تم المسح", "Cleared")); render(true)
        }
        row(L.s("مسح سجل «شوهد مؤخراً»", "Clear “Recently watched”"), "${Library.list(this).size}") {
            Library.list(this).forEach { Library.remove(this, it.label) }; toast(L.s("تم المسح", "Cleared")); render(true)
        }

        section(L.s("القارئ", "Drive"))
        row(L.s("تشخيص القارئ", "Drive diagnostics"), "🩺", L.s("اختبار القراءة والكهرباء والمنطقة", "Tests reading, power and region")) { startActivity(Intent(this, DiagActivity::class.java)) }

        section(L.s("حول البرنامج", "About"))
        row("DiscPlayer-TV Premium", L.s("الإصدار", "Version") + " ${BuildConfig.VERSION_NAME}", "github.com/Cruyfford/DiscPlayer-TV-Premium") {}

        if (focused != null) list.getChildAt(focused)?.requestFocus()
    }

    private fun editKey(pref: String, title: String) {
        val input = EditText(this).apply {
            setSingleLine(true); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setText(artwork.getString(pref, ""))
        }
        AlertDialog.Builder(this, R.style.DialogTheme).setTitle(title).setView(input)
            .setPositiveButton(L.s("حفظ", "Save")) { _, _ -> artwork.edit().putString(pref, input.text.toString().trim()).apply(); render(true) }
            .setNegativeButton(L.s("إلغاء", "Cancel"), null).show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
