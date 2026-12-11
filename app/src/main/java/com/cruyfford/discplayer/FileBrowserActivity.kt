package com.cruyfford.discplayer

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File

/**
 * Browses USB sticks / hard disks (and the TV's own storage) and plays any film or song with VLC:
 * MKV, MP4, AVI, MOV, WMV, FLV, WebM, MPG, VOB, TS/M2TS, RMVB, ISO and VIDEO_TS folders (with DVD menus),
 * MP3, FLAC, WAV, AAC… Subtitle files next to the film (.srt, .ass…) are loaded automatically by VLC.
 */
class FileBrowserActivity : Activity() {

    companion object {
        val VIDEO = setOf("mkv", "mp4", "m4v", "avi", "mov", "wmv", "flv", "f4v", "webm", "mpg", "mpeg", "m2v", "vob", "ts",
            "m2ts", "mts", "tp", "trp", "3gp", "3g2", "ogv", "ogm", "rm", "rmvb", "divx", "xvid", "asf", "dat", "mxf", "dv", "evo", "hevc", "h264", "y4m")
        val AUDIO = setOf("mp3", "flac", "wav", "aac", "m4a", "ogg", "oga", "opus", "wma", "ape", "alac", "aif", "aiff", "dts", "ac3", "eac3",
            "mka", "mpc", "wv", "tta", "amr", "mid", "midi", "dsf", "dff")
        val DISC = setOf("iso", "img", "nrg", "mdf", "bin")

        fun kind(f: File): String? {
            if (f.isDirectory) return if (isDvdFolder(f)) "dvd" else null
            val e = f.extension.lowercase()
            return when (e) { in VIDEO -> "video"; in AUDIO -> "audio"; in DISC -> "disc"; else -> null }
        }

        fun isDvdFolder(f: File) = f.isDirectory && (f.name.equals("VIDEO_TS", true) ||
            f.listFiles()?.any { it.isDirectory && it.name.equals("VIDEO_TS", true) } == true)

        fun hasAllFiles() = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()

        /** Opens the "all files access" screen; on TVs without it, explains the one-line adb command. */
        fun askAllFiles(a: Activity) {
            if (Build.VERSION.SDK_INT < 30) return
            val tries = listOf(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${a.packageName}")),
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${a.packageName}")),
            )
            for (i in tries) if (runCatching { a.startActivity(i) }.isSuccess) {
                Toast.makeText(a, L.s("فعّل «السماح بالوصول لإدارة كل الملفات» ثم ارجع", "Turn on “Allow access to manage all files”, then come back"), Toast.LENGTH_LONG).show(); return
            }
            AlertDialog.Builder(a, R.style.DialogTheme)
                .setTitle(L.s("التلفزيون ما فيه شاشة هذي الصلاحية", "This TV has no screen for this permission"))
                .setMessage(L.s("الأفلام والأغاني تشتغل بدونها. لملفات ISO والترجمات فعّلها مرة وحدة من الكمبيوتر:\n\n",
                    "Movies and music play without it. For ISO files and subtitles, turn it on once from a computer:\n\n") +
                    "adb shell appops set ${a.packageName} MANAGE_EXTERNAL_STORAGE allow")
                .setPositiveButton(L.s("حسناً", "OK"), null).show()
        }
    }

    private class Volume(val name: String, val dir: File, val removable: Boolean)

    private lateinit var title: TextView
    private lateinit var pathText: TextView
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private var current: File? = null
    private var volumes: List<Volume> = emptyList()
    private val focusMemory = HashMap<String, Int>()
    private val mountReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { if (current == null) showVolumes() else if (current?.exists() != true) showVolumes() }
    }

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
        title = Ui.text(c, L.s("الفلاشة والملفات", "USB & Files"), 30f, bold = true)
        head.addView(title)
        column.addView(head)
        pathText = Ui.text(c, "", 15f, Ui.SUB).apply { textDirection = View.TEXT_DIRECTION_LTR; textAlignment = View.TEXT_ALIGNMENT_VIEW_END; maxLines = 1 }
        column.addView(pathText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4); bottomMargin = dp(10) })
        scroll = ScrollView(c).apply { isVerticalScrollBarEnabled = true; clipChildren = false; clipToPadding = false }
        list = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false; setPadding(dp(14), dp(6), dp(14), dp(40)) }
        scroll.addView(list)
        column.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        root.addView(column, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply {
            leftMargin = dp(70); rightMargin = dp(70); topMargin = dp(34)
        })
        setContentView(root)
        askPermissions()
        val last = (intent.getStringExtra("dir") ?: getSharedPreferences("files", 0).getString("last", null))?.let { File(it) }
        if (last != null && last.isDirectory && last.canRead() && (intent.getStringExtra("snap") == null || intent.hasExtra("dir"))) open(last) else showVolumes()
        Snap.schedule(this)
    }

    override fun onStart() {
        super.onStart()
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED); addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_REMOVED); addAction(Intent.ACTION_MEDIA_EJECT); addDataScheme("file")
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(mountReceiver, f, Context.RECEIVER_EXPORTED) else registerReceiver(mountReceiver, f)
    }

    override fun onStop() {
        runCatching { unregisterReceiver(mountReceiver) }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        // Back from the player or the permission screen: refresh (progress marks, newly visible files).
        current?.let { if (it.exists()) render(it, keepFocus = true) else showVolumes() } ?: showVolumes()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) Ui.fullscreen(window)
    }

    private fun askPermissions() {
        val need = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO)
            else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (Build.VERSION.SDK_INT >= 23 && missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 7)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        current?.let { render(it) } ?: showVolumes()
    }

    // ------------------------------------------------------------ volumes

    private fun findVolumes(): List<Volume> {
        val out = ArrayList<Volume>()
        val sm = getSystemService(StorageManager::class.java)
        if (Build.VERSION.SDK_INT >= 24) runCatching {
            for (v in sm.storageVolumes) {
                if (v.state != Environment.MEDIA_MOUNTED && v.state != Environment.MEDIA_MOUNTED_READ_ONLY) continue
                val dir = if (Build.VERSION.SDK_INT >= 30) v.directory
                    else runCatching { v.javaClass.getMethod("getPathFile").invoke(v) as File }.getOrNull()
                if (dir == null) continue
                out += Volume(v.getDescription(this), dir, v.isRemovable)
            }
        }
        // Older systems or vendor mounts not listed above.
        File("/storage").listFiles()?.filter { it.isDirectory && it.name != "self" && it.name != "emulated" && it.canRead() }?.forEach { d ->
            if (out.none { it.dir.absolutePath == d.absolutePath }) out += Volume(d.name, d, true)
        }
        if (out.none { !it.removable }) out += Volume(L.s("ذاكرة الجهاز", "TV storage"), Environment.getExternalStorageDirectory(), false)
        return out.sortedByDescending { it.removable }
    }

    private fun showVolumes() {
        current = null
        volumes = findVolumes()
        title.text = L.s("الفلاشة والملفات", "USB & Files")
        pathText.text = ""
        list.removeAllViews()
        if (!hasAllFiles()) row("🔓", L.s("اسمح بالوصول لكل الملفات", "Allow access to all files"), L.s("عشان تظهر ملفات ISO والترجمات وكل الصيغ", "So ISO files, subtitles and every format show up"), "") { askAllFiles(this) }
        val usb = volumes.filter { it.removable }
        if (usb.isEmpty()) {
            list.addView(Ui.text(this, L.s("ما فيه فلاشة موصّلة. وصّل الفلاشة أو الهارديسك في التلفزيون، وبتظهر هنا تلقائياً.", "No USB stick connected. Plug a USB stick or hard disk into the TV and it will show up here."), 18f, Ui.SUB).apply {
                setPadding(dp(14), dp(10), dp(14), dp(18))
            })
        }
        volumes.forEach { v ->
            val free = runCatching { android.os.StatFs(v.dir.path).let { L.s("متاح %.1f من %.1f GB", "%.1f of %.1f GB free").f(it.availableBytes / 1e9, it.totalBytes / 1e9) } }.getOrDefault("")
            row(if (v.removable) "💾" else "📺", v.name, free, "") { open(v.dir) }
        }
        list.post { firstRow()?.requestFocus() }
    }

    // --------------------------------------------------------------- folders

    private fun open(dir: File) {
        current = dir
        getSharedPreferences("files", 0).edit().putString("last", dir.absolutePath).apply()
        render(dir)
    }

    private fun naturalKey(s: String): String =
        Regex("\\d+").replace(s.lowercase()) { it.value.padStart(10, '0') }

    private fun mediaIn(dir: File): List<File> =
        (dir.listFiles() ?: emptyArray()).filter { !it.isHidden && it.isFile && kind(it) != null }.sortedBy { naturalKey(it.name) }

    private fun render(dir: File, keepFocus: Boolean = false) {
        val volume = volumes.ifEmpty { findVolumes().also { volumes = it } }.firstOrNull { dir.absolutePath.startsWith(it.dir.absolutePath) }
        title.text = if (volume != null && dir.absolutePath == volume.dir.absolutePath) volume.name else dir.name
        pathText.text = volume?.let { dir.absolutePath.replaceFirst(it.dir.absolutePath, it.name) } ?: dir.absolutePath
        val focusIndex = if (keepFocus) list.findFocus()?.let { f -> (0 until list.childCount).firstOrNull { list.getChildAt(it) === f } } else null
        list.removeAllViews()
        row("⬆", L.s("رجوع", "Back"), "", "") { goUp() }
        val entries = dir.listFiles()
        if (entries == null) {
            list.addView(Ui.text(this, L.s("ما قدرت أقرأ هذا المجلد. اسمح للبرنامج بالوصول للملفات.", "Couldn't read this folder. Allow the app to access files."), 18f, Ui.SUB).apply { setPadding(dp(14), dp(12), dp(14), dp(12)) })
            row("🔓", L.s("طلب الصلاحية", "Ask for permission"), "", "") { askPermissions(); askAllFiles(this) }
            list.post { firstRow()?.requestFocus() }
            return
        }
        if (isDvdFolder(dir)) row("📀", L.s("تشغيل كقرص DVD (مع القوائم)", "Play as a DVD (with menus)"), dir.name, "") { play(dir, emptyList()) }
        val folders = entries.filter { it.isDirectory && !it.isHidden && !it.name.equals("VIDEO_TS", true) }.sortedBy { naturalKey(it.name) }
        val media = mediaIn(dir)
        folders.take(500).forEach { f ->
            val dvd = isDvdFolder(f)
            row(if (dvd) "📀" else "📁", f.name, if (dvd) L.s("قرص DVD", "DVD") else "", "") { if (dvd) play(f, emptyList()) else open(f) }
        }
        val playlist = media.filter { kind(it) == "video" || kind(it) == "audio" }
        media.take(2000).forEach { f ->
            val k = kind(f)
            val icon = when (k) { "audio" -> "🎵"; "disc" -> "💿"; else -> "🎬" }
            val pos = Resume.getFile(this, f)
            val extra = if (pos > 0) L.s("⏵ متابعة من ${Ui.formatTime(pos)}", "⏵ Resume from ${Ui.formatTime(pos)}") else ""
            row(icon, f.name, "${f.extension.uppercase()}  ·  ${size(f.length())}", extra) {
                play(f, if (k == "video" || k == "audio") playlist.filter { kind(it) == k } else emptyList())
            }
        }
        if (folders.isEmpty() && media.isEmpty()) {
            list.addView(Ui.text(this, if (hasAllFiles()) L.s("المجلد فاضي، أو ما فيه أفلام أو أغاني.", "This folder is empty, or has no movies or music.") else
                L.s("ما فيه أفلام ظاهرة هنا. إذا عندك ملفات ISO أو ترجمات، اسمح بالوصول لكل الملفات من الإعدادات.", "No movies visible here. For ISO files or subtitles, allow access to all files in Settings."), 18f, Ui.SUB).apply {
                setPadding(dp(14), dp(12), dp(14), dp(12))
            })
        }
        list.post {
            val target = focusIndex ?: focusMemory[dir.absolutePath]
            (target?.let { list.getChildAt(it) }?.takeIf { it.isFocusable } ?: list.getChildAt(1)?.takeIf { it.isFocusable } ?: firstRow())?.requestFocus()
        }
    }

    private fun size(b: Long) = when {
        b >= 1_000_000_000 -> "%.2f GB".f(b / 1e9)
        b >= 1_000_000 -> "%.0f MB".f(b / 1e6)
        else -> "%.0f KB".f(b / 1e3)
    }

    private fun goUp() {
        val dir = current ?: run { finish(); return }
        val vol = volumes.firstOrNull { dir.absolutePath == it.dir.absolutePath }
        val parent = dir.parentFile
        if (vol != null || parent == null || !parent.canRead()) { showVolumes(); return }
        current = parent
        getSharedPreferences("files", 0).edit().putString("last", parent.absolutePath).apply()
        render(parent)
        list.post {
            val i = (0 until list.childCount).firstOrNull { (list.getChildAt(it).tag as? String) == dir.name }
            i?.let { list.getChildAt(it).requestFocus() }
        }
    }

    private fun play(f: File, playlist: List<File>) {
        current?.let { d -> focusMemory[d.absolutePath] = list.findFocus()?.let { v -> list.indexOfChild(v) } ?: 1 }
        startActivity(Intent(this, PlayerActivity::class.java)
            .putExtra(PlayerActivity.EXTRA_PATH, f.absolutePath)
            .putExtra(PlayerActivity.EXTRA_PLAYLIST, playlist.map { it.absolutePath }.toTypedArray())
            // Emulator test only: run automatic subtitle sync once playing.
            .putExtra("autosync", intent.getBooleanExtra("autosync", false)))
    }

    // ------------------------------------------------------------------ rows

    private fun firstRow(): View? = (0 until list.childCount).map { list.getChildAt(it) }.firstOrNull { it.isFocusable }

    private fun row(icon: String, name: String, detail: String, badge: String, onClick: () -> Unit) {
        val c = this
        val r = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(12))
            isFocusable = true
            isClickable = true
            tag = name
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
        // Type badge instead of an emoji: the file's format, or what the row is.
        val fileExt = name.substringAfterLast('.', "").uppercase().take(4)
        val label = when (icon) {
            "📁" -> "DIR"; "📀" -> "DVD"; "⬆" -> "↑"; "🔓" -> "!"; "💾" -> "USB"; "📺" -> "TV"
            else -> fileExt.ifBlank { "•" }
        }
        val tint = when (icon) { "🎵" -> 0xFF7FD8FF.toInt(); "🎬", "💿", "📀" -> Ui.ACCENT; else -> Ui.TEXT_SOFT }
        val tintBg = when (icon) { "🎵" -> 0x247FD8FF; "🎬", "💿", "📀" -> 0x24F5B83D; else -> Ui.GLASS }
        r.addView(Ui.text(c, label, 12f, tint, true).apply {
            gravity = Gravity.CENTER; textDirection = View.TEXT_DIRECTION_LTR; maxLines = 1
            background = Ui.rounded(c, tintBg, 12)
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        val texts = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, dp(12), 0) }
        texts.addView(Ui.text(c, name, 20f, Ui.TEXT, true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE })
        if (detail.isNotBlank()) texts.addView(Ui.text(c, detail, 14f, Ui.SUB))
        r.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (badge.isNotBlank()) r.addView(Ui.text(c, badge, 15f, Ui.ACCENT, true))
        list.addView(r, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) { if (current == null) finish() else goUp() }
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
