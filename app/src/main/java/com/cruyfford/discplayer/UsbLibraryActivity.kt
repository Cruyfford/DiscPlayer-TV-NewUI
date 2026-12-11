package com.cruyfford.discplayer

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.storage.StorageManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * "مكتبة الفلاشة": everything on the USB stick as covers instead of folders.
 *  - A folder the user designed (USB Menu Studio PRO's VIDEO_TS + USBMenuStudio.project.json, or any VIDEO_TS)
 *    is one card: its title from the project, its picture from cover.png / menu.png or the menu itself.
 *  - A "USB HD" folder (cover.png + episodes/) or any folder of several videos is one series card with its cover.
 *  - Single films get the poster next to them (same name .jpg/.png) or one found online from the file name.
 */
class UsbLibraryActivity : Activity() {

    private class Item(
        val kind: String, // movie, series, dvd, audio
        var title: String,
        val target: File,
        val cover: File?,
        val files: List<File>,
        val added: Long,
    )

    private lateinit var content: LinearLayout
    private lateinit var countText: TextView
    private lateinit var chipsRow: LinearLayout
    private val io = Executors.newSingleThreadExecutor()
    private val art = Executors.newFixedThreadPool(2)
    private var items: List<Item> = emptyList()
    private var filter = "all"
    private var destroyed = false
    private var scanning = false
    private val prefs by lazy { getSharedPreferences("usblib", 0) }

    private val mounts = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { content.postDelayed({ scan() }, 1500) }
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
        val scroll = ScrollView(c).apply { isVerticalScrollBarEnabled = false; clipChildren = false; clipToPadding = false }
        val column = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false; clipToPadding = false
            setPadding(dp(48), dp(28), dp(48), dp(48))
        }
        scroll.addView(column, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // Header: title and counts, then "Folders" (the classic browser) and "Refresh".
        val head = Ui.row(c).apply { clipChildren = false; clipToPadding = false }
        val titles = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(Ui.text(c, L.s("مكتبة الفلاشة", "USB library"), 30f, bold = true))
        countText = Ui.text(c, "", 14f, Ui.SUB)
        titles.addView(countText)
        head.addView(titles, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (!FileBrowserActivity.hasAllFiles()) {
            head.addView(Ui.button(c, L.s("السماح بكل الملفات", "Allow all files"), false) { FileBrowserActivity.askAllFiles(this) },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(12) })
        }
        head.addView(Ui.button(c, L.s("المجلدات", "Folders"), false) { startActivity(Intent(this, FileBrowserActivity::class.java)) },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(12) })
        head.addView(Ui.button(c, L.s("تحديث", "Refresh"), false) { scan() })
        column.addView(head, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        chipsRow = Ui.row(c).apply { clipChildren = false; clipToPadding = false; setPadding(0, dp(16), 0, dp(8)) }
        column.addView(chipsRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        content = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        column.addView(content, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setContentView(root)

        val f = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addDataScheme("file")
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(mounts, f, Context.RECEIVER_EXPORTED) else registerReceiver(mounts, f)

        askPermissions()
        renderChips()
        scan()
        Snap.schedule(this)
    }

    override fun onResume() {
        super.onResume()
        // Back from the player: refresh the "continue watching" row.
        if (items.isNotEmpty()) render()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) Ui.fullscreen(window)
    }

    override fun onDestroy() {
        destroyed = true
        runCatching { unregisterReceiver(mounts) }
        io.shutdownNow(); art.shutdownNow()
        super.onDestroy()
    }

    private fun askPermissions() {
        if (Build.VERSION.SDK_INT < 23) return
        val need = if (Build.VERSION.SDK_INT >= 33)
            arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO, Manifest.permission.READ_MEDIA_IMAGES)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 8)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        scan()
    }

    // ------------------------------------------------------------------ scanning

    private val skipDirs = setOf("android", "lost.dir", "system volume information", "\$recycle.bin", "audio_ts", "dcim", ".thumbnails")
    private val coverNames = listOf("cover", "folder", "poster", "menu", "thumb", "front")
    private val imageExt = setOf("png", "jpg", "jpeg", "webp")

    private fun scan() {
        if (scanning || destroyed) return
        scanning = true
        content.removeAllViews()
        content.addView(Ui.text(this, L.s("جاري قراءة الفلاشة…", "Reading the USB stick…"), 18f, Ui.SUB).apply { setPadding(0, dp(24), 0, 0) })
        io.execute {
            val found = runCatching { collect() }.getOrDefault(emptyList())
            runOnUiThread {
                scanning = false
                if (destroyed) return@runOnUiThread
                items = found
                render()
            }
        }
    }

    private fun roots(): List<File> {
        val out = LinkedHashSet<String>()
        if (Build.VERSION.SDK_INT >= 24) runCatching {
            val sm = getSystemService(StorageManager::class.java)
            for (v in sm.storageVolumes) {
                if (!v.isRemovable) continue
                if (v.state != Environment.MEDIA_MOUNTED && v.state != Environment.MEDIA_MOUNTED_READ_ONLY) continue
                val dir = if (Build.VERSION.SDK_INT >= 30) v.directory
                    else runCatching { v.javaClass.getMethod("getPathFile").invoke(v) as File }.getOrNull()
                if (dir != null) out += dir.absolutePath
            }
        }
        File("/storage").listFiles()?.filter { it.isDirectory && it.name != "self" && it.name != "emulated" && it.canRead() }
            ?.forEach { out += it.absolutePath }
        if (out.isEmpty()) {
            // No USB stick: the TV's own film folders.
            val ext = Environment.getExternalStorageDirectory()
            listOf("Movies", "Download", "Video", "Videos").map { File(ext, it) }.filter { it.isDirectory }.forEach { out += it.absolutePath }
        }
        return out.map { File(it) }
    }

    private fun collect(): List<Item> {
        val out = ArrayList<Item>()
        var budget = 6000
        fun walk(dir: File, depth: Int) {
            if (budget <= 0 || depth > 6 || destroyed) return
            val entries = dir.listFiles()?.filter { !it.isHidden && !it.name.startsWith(".") } ?: return
            budget -= entries.size
            val cover = coverIn(entries)

            // A designed DVD (USB Menu Studio PRO) or any VIDEO_TS folder: one card, played with its menus.
            if (entries.any { it.isDirectory && it.name.equals("VIDEO_TS", true) }) {
                out += Item("dvd", dvdTitle(dir, depth), dir, cover, emptyList(), dir.lastModified())
                return
            }
            // "USB HD" folder: cover.png + episodes/ (menus/ and media/ belong to it).
            val episodesDir = entries.firstOrNull { it.isDirectory && it.name.equals("episodes", true) }
            if (episodesDir != null) {
                val eps = videosIn(episodesDir.listFiles()?.toList() ?: emptyList())
                if (eps.isNotEmpty()) {
                    out += Item("series", projectTitle(dir) ?: pretty(dir.name), episodesDir, cover, eps, eps.maxOf { it.lastModified() })
                    return
                }
            }

            val videos = videosIn(entries)
            val audio = entries.filter { it.isFile && it.extension.lowercase() in FileBrowserActivity.AUDIO }.sortedBy { natural(it.name) }
            entries.filter { it.isFile && it.extension.lowercase() in FileBrowserActivity.DISC }.forEach { iso ->
                out += Item("dvd", pretty(iso.nameWithoutExtension), iso, sidecar(iso, entries), emptyList(), iso.lastModified())
            }
            if (videos.size >= 2 && depth > 0) {
                out += Item("series", projectTitle(dir) ?: pretty(dir.name), dir, cover, videos, videos.maxOf { it.lastModified() })
            } else videos.forEach { v ->
                out += Item("movie", pretty(v.nameWithoutExtension), v, sidecar(v, entries) ?: cover?.takeIf { videos.size == 1 && depth > 0 }, listOf(v), v.lastModified())
            }
            if (audio.isNotEmpty()) out += Item("audio", if (depth == 0) L.s("أغاني", "Music") else pretty(dir.name), dir, cover, audio, audio.maxOf { it.lastModified() })

            entries.filter { it.isDirectory && it.name.lowercase() !in skipDirs }.sortedBy { natural(it.name) }.forEach { walk(it, depth + 1) }
        }
        roots().forEach { walk(it, 0) }
        return out
    }

    private fun videosIn(entries: List<File>) =
        entries.filter { it.isFile && !it.isHidden && it.extension.lowercase() in FileBrowserActivity.VIDEO }.sortedBy { natural(it.name) }

    private fun natural(s: String) = Regex("\\d+").replace(s.lowercase()) { it.value.padStart(10, '0') }

    /** cover.png, folder.jpg, poster.jpg, menu.png… or the only picture in the folder. */
    private fun coverIn(entries: List<File>): File? {
        val images = entries.filter { it.isFile && it.extension.lowercase() in imageExt }
        for (n in coverNames) images.firstOrNull { it.nameWithoutExtension.equals(n, true) }?.let { return it }
        return images.singleOrNull()
    }

    /** "Film.mkv" → "Film.jpg" / "Film.png" / "Film-poster.jpg" next to it. */
    private fun sidecar(f: File, entries: List<File>): File? {
        val base = f.nameWithoutExtension
        return entries.firstOrNull {
            it.isFile && it.extension.lowercase() in imageExt &&
                (it.nameWithoutExtension.equals(base, true) || it.nameWithoutExtension.equals("$base-poster", true))
        }
    }

    /** The title typed in USB Menu Studio PRO (USBMenuStudio.project.json or project.json / menu.json). */
    private fun projectTitle(dir: File): String? {
        for (n in listOf("USBMenuStudio.project.json", "menu.json", "project.json")) {
            val f = File(dir, n)
            if (!f.isFile) continue
            val t = runCatching { JSONObject(f.readText()).optString("title") }.getOrNull()
            if (!t.isNullOrBlank()) return t.trim()
        }
        return null
    }

    private fun dvdTitle(dir: File, depth: Int) = projectTitle(dir) ?: if (depth == 0) L.s("قرص DVD", "DVD") else pretty(dir.name)

    private val junk = Regex(
        "(?i)\\b((19|20)\\d\\d|2160p|1080p|720p|480p|4k|uhd|x264|x265|h264|h265|hevc|bluray|blu ray|brrip|bdrip|webrip|web dl|web|dvdrip|hdrip|hdtv|aac|ac3|dts|remux|10bit|arabic|subbed|dubbed)\\b.*$"
    )

    /** "The.Matrix.1999.1080p.BluRay.x264" → "The Matrix". */
    private fun pretty(name: String): String {
        val s = name.replace('_', ' ').replace('.', ' ').replace(Regex("\\s+"), " ").trim()
        val cut = junk.replace(s, "").replace(Regex("[\\[(\\-\\s]+$"), "").trim()
        return cut.ifBlank { s }
    }

    // ------------------------------------------------------------------ screen

    private val filters = listOf(
        "all" to L.s("الكل", "All"),
        "dvd" to L.s("مجلداتي وأقراص DVD", "My discs & DVDs"),
        "series" to L.s("مسلسلات", "Series"),
        "movie" to L.s("أفلام", "Movies"),
        "audio" to L.s("أغاني", "Music"),
    )

    private fun renderChips() {
        chipsRow.removeAllViews()
        filters.forEach { (id, name) ->
            val on = id == filter
            val chip = Ui.text(this, name, 15f, if (on) Ui.BG_TOP else Ui.TEXT, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(18), dp(8), dp(18), dp(8))
                Ui.focusStyle(this, if (on) Ui.TEXT else Ui.GLASS, if (on) Ui.TEXT else Ui.CARD_FOCUS, 999)
                setOnClickListener { filter = id; renderChips(); render(); chipsRow.findViewWithTag<View>(id)?.requestFocus() }
                tag = id
            }
            chipsRow.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(10) })
        }
    }

    private fun render() {
        content.removeAllViews()
        val n = { k: String -> items.count { it.kind == k } }
        countText.text = L.s(
            "${n("dvd")} مجلد/قرص · ${n("series")} مسلسل · ${n("movie")} فيلم · ${n("audio")} ألبوم",
            "${n("dvd")} discs · ${n("series")} series · ${n("movie")} movies · ${n("audio")} albums",
        )
        if (items.isEmpty()) {
            content.addView(Ui.text(this, L.s("ما لقيت أفلام في الفلاشة. وصّل الفلاشة أو الهارديسك وبتظهر هنا تلقائياً.",
                "No films found. Plug in a USB stick or hard disk and they will show up here."), 18f, Ui.SUB).apply { setPadding(0, dp(24), 0, dp(16)) })
            content.addView(Ui.button(this, L.s("فتح المجلدات", "Open folders"), true) { startActivity(Intent(this, FileBrowserActivity::class.java)) },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            chipsRow.getChildAt(0)?.requestFocus()
            return
        }
        if (filter == "all") {
            val resume = items.filter { it.kind == "movie" || it.kind == "series" }
                .mapNotNull { item -> item.files.firstOrNull { Resume.getFile(this, it) > 0 }?.let { item to it } }
                .take(12)
            if (resume.isNotEmpty()) addRow(L.s("تابع المشاهدة", "Continue watching"), resume.map { (item, f) -> resumeCard(item, f) })
        }
        val order = listOf("dvd", "series", "movie", "audio").filter { filter == "all" || it == filter }
        for (k in order) {
            val list = items.filter { it.kind == k }.sortedByDescending { it.added }
            if (list.isEmpty()) continue
            val name = filters.first { it.first == k }.second
            addRow(name, list.map { card(it) })
        }
        if (content.childCount == 0) content.addView(Ui.text(this, L.s("ما فيه شيء من هذا النوع.", "Nothing of this kind."), 17f, Ui.SUB).apply { setPadding(0, dp(24), 0, 0) })
    }

    private fun addRow(name: String, cards: List<View>) {
        content.addView(Ui.text(this, name, 19f, Ui.TEXT, true).apply { setPadding(0, dp(18), 0, dp(4)) })
        val hs = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; clipChildren = false; clipToPadding = false
            layoutDirection = L.dir
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = L.dir
            clipChildren = false; clipToPadding = false
            setPadding(dp(8), dp(10), dp(8), dp(6))
        }
        cards.forEach { row.addView(it) }
        hs.addView(row, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        content.addView(hs, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun label(item: Item) = when (item.kind) {
        "dvd" -> if (item.target.isFile) item.target.extension.uppercase() else "DVD"
        "series" -> L.s("مسلسل", "SERIES")
        "audio" -> "♪"
        else -> item.target.extension.uppercase()
    }

    private fun detail(item: Item) = when (item.kind) {
        "dvd" -> if (item.target.isFile) L.s("ملف قرص", "Disc image") else L.s("بالقوائم", "With menus")
        "series" -> L.s("${item.files.size} حلقة", "${item.files.size} episodes")
        "audio" -> L.s("${item.files.size} أغنية", "${item.files.size} songs")
        else -> item.target.extension.uppercase()
    }

    private fun roundedOutline(r: Float) = object : ViewOutlineProvider() {
        override fun getOutline(v: View, o: Outline) { o.setRoundRect(0, 0, v.width, v.height, r) }
    }

    private fun makeFrame(w: Int, h: Int, item: Item, onClick: () -> Unit): Pair<FrameLayout, ImageView> {
        val frame = FrameLayout(this).apply {
            setPadding(dp(3), dp(3), dp(3), dp(3))
            Ui.focusStyle(this, Ui.CARD, Ui.CARD_FOCUS, 12)
            setOnClickListener { onClick() }
        }
        frame.addView(Ui.text(this, label(item), 15f, Ui.ACCENT, true).apply { gravity = Gravity.CENTER; textDirection = View.TEXT_DIRECTION_LTR },
            FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            outlineProvider = roundedOutline(dp(10).toFloat()); clipToOutline = true
        }
        frame.addView(img, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        frame.layoutParams = LinearLayout.LayoutParams(w, h)
        return frame to img
    }

    private fun card(item: Item): View {
        // Designed discs and series show their cover wide (16:9 like the menu); films as posters.
        val wide = item.kind == "dvd" || item.kind == "series" || item.kind == "audio"
        val w = dp(if (wide) 250 else 132)
        val h = dp(if (wide) 141 else 198)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        val (frame, img) = makeFrame(w, h, item) { open(item) }
        box.addView(frame)
        val title = Ui.text(this, item.title, 15f, Ui.TEXT, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        box.addView(title, LinearLayout.LayoutParams(w, WRAP_CONTENT).apply { topMargin = dp(8) })
        box.addView(Ui.text(this, detail(item), 12f, Ui.SUB).apply { maxLines = 1 }, LinearLayout.LayoutParams(w, WRAP_CONTENT))
        box.layoutParams = LinearLayout.LayoutParams(w, WRAP_CONTENT).apply { marginEnd = dp(18) }
        loadArt(item, img, title)
        return box
    }

    private fun resumeCard(item: Item, f: File): View {
        val w = dp(250)
        val h = dp(141)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        val (frame, img) = makeFrame(w, h, item) { play(f, item.files) }
        box.addView(frame)
        val pos = Resume.getFile(this, f)
        val title = Ui.text(this, item.title, 15f, Ui.TEXT, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        box.addView(title, LinearLayout.LayoutParams(w, WRAP_CONTENT).apply { topMargin = dp(8) })
        val where = if (item.kind == "series") pretty(f.nameWithoutExtension) + " · " else ""
        box.addView(Ui.text(this, where + L.s("متابعة من ${Ui.formatTime(pos)}", "Resume from ${Ui.formatTime(pos)}"), 12f, Ui.ACCENT).apply { maxLines = 1 },
            LinearLayout.LayoutParams(w, WRAP_CONTENT))
        box.layoutParams = LinearLayout.LayoutParams(w, WRAP_CONTENT).apply { marginEnd = dp(18) }
        loadArt(item, img, title)
        return box
    }

    // ------------------------------------------------------------------ pictures

    private fun decode(f: File, maxW: Int): Bitmap? = runCatching {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, o)
        var s = 1
        while (o.outWidth / (s * 2) >= maxW) s *= 2
        BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = s })
    }.getOrNull()

    /** A still of the designed menu itself, for a VIDEO_TS folder without a picture next to it. */
    private fun menuStill(dir: File): Bitmap? {
        val cache = File(cacheDir, "menu_${dir.absolutePath.hashCode()}_${dir.lastModified()}.png")
        if (cache.exists()) return BitmapFactory.decodeFile(cache.absolutePath)
        val ts = dir.listFiles()?.firstOrNull { it.isDirectory && it.name.equals("VIDEO_TS", true) } ?: return null
        val vobs = listOf("VIDEO_TS.VOB", "VTS_01_0.VOB", "VTS_01_1.VOB")
            .mapNotNull { n -> ts.listFiles()?.firstOrNull { it.name.equals(n, true) && it.length() > 0 } }
        for (v in vobs) {
            val r = MediaMetadataRetriever()
            val b = runCatching {
                r.setDataSource(v.absolutePath)
                r.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: r.getFrameAtTime(0)
            }.getOrNull()
            runCatching { r.release() }
            if (b != null) {
                runCatching { cache.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 90, it) } }
                return b
            }
        }
        // No MPEG-2 decoder for the system retriever (many TVs and emulators): let VLC draw one frame.
        for (v in vobs) {
            val b = runCatching { vlcStill(v) }.getOrNull()
            if (b != null) {
                runCatching { cache.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 90, it) } }
                return b
            }
        }
        return null
    }

    /** Plays a few frames with no screen and VLC's scene filter writing them as PNG; returns the first one. */
    private fun vlcStill(vob: File): Bitmap? {
        val dir = File(cacheDir, "scene_${System.nanoTime()}").apply { mkdirs() }
        val lib = org.videolan.libvlc.LibVLC(this, arrayListOf(
            "--vout=dummy", "--aout=dummy", "--no-audio", "--no-osd", "--no-spu",
            "--video-filter=scene", "--scene-format=png", "--scene-path=${dir.absolutePath}",
            "--scene-prefix=still", "--scene-ratio=5", "--scene-replace",
        ))
        try {
            val media = org.videolan.libvlc.Media(lib, vob.absolutePath)
            media.addOption(":start-time=1.0")
            media.addOption(":no-audio")
            val mp = org.videolan.libvlc.MediaPlayer(lib)
            mp.media = media
            media.release()
            mp.play()
            var found: Bitmap? = null
            var tries = 0
            while (found == null && tries < 40 && !destroyed) {
                Thread.sleep(200)
                tries++
                val png = dir.listFiles()?.firstOrNull { it.extension.equals("png", true) && it.length() > 0 }
                if (png != null) {
                    Thread.sleep(200)
                    found = BitmapFactory.decodeFile(png.absolutePath)
                }
            }
            runCatching { mp.stop() }
            runCatching { mp.release() }
            return found
        } finally {
            runCatching { lib.release() }
            dir.deleteRecursively()
        }
    }

    private fun loadArt(item: Item, img: ImageView, title: TextView) {
        val key = item.target.absolutePath
        prefs.getString("t:$key", null)?.let { if (it.isNotBlank()) { item.title = it; title.text = it } }
        art.execute {
            if (destroyed) return@execute
            var b: Bitmap? = item.cover?.let { decode(it, 600) }
            if (b == null && item.kind == "dvd" && item.target.isDirectory) b = runCatching { menuStill(item.target) }.getOrNull()
            if (b == null && item.kind == "movie") b = runCatching { onlinePoster(item) }.getOrNull()
            if (b != null && !destroyed) runOnUiThread {
                img.setImageBitmap(b)
                title.text = item.title
            }
        }
    }

    /** Poster and Arabic name from the file name (same lookup the disc screen uses), remembered per file. */
    private fun onlinePoster(item: Item): Bitmap? {
        val key = item.target.absolutePath
        var url = prefs.getString("u:$key", null)
        if (url == null) {
            val q = MovieLookup.cleanLabel(item.title) ?: return null
            val tmdb = getSharedPreferences("artwork", 0).getString("tmdb", "") ?: ""
            val info = runCatching { MovieLookup.search(q, tmdb) }.getOrNull()
            url = info?.posterUrl ?: ""
            val name = info?.let { if (L.en) it.title else it.arabicTitle.ifBlank { it.title } }.orEmpty()
            prefs.edit().putString("u:$key", url).putString("t:$key", name).apply()
            if (name.isNotBlank()) item.title = name
        }
        return if (url.isBlank()) null else MovieLookup.poster(this, url)
    }

    // ------------------------------------------------------------------ open

    private fun play(f: File, playlist: List<File>) {
        startActivity(Intent(this, PlayerActivity::class.java)
            .putExtra(PlayerActivity.EXTRA_PATH, f.absolutePath)
            .putExtra(PlayerActivity.EXTRA_PLAYLIST, playlist.map { it.absolutePath }.toTypedArray()))
    }

    private fun open(item: Item) {
        when (item.kind) {
            "dvd" -> play(item.target, emptyList())
            "movie" -> play(item.target, emptyList())
            "audio" -> play(item.files.first(), item.files)
            else -> startActivity(Intent(this, FileBrowserActivity::class.java).putExtra("dir", item.target.absolutePath))
        }
    }
}
