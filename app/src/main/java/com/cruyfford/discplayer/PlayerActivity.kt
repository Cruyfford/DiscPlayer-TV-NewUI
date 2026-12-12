package com.cruyfford.discplayer

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout

/**
 * Netflix-style player: big centre controls, seek bar, side panel for audio, subtitles, picture,
 * chapters and playback options. Also plays the real DVD menus (menu mode), auto-plays the next
 * episode with a countdown, skips intros, and has a sleep timer and night audio mode.
 */
class PlayerActivity : Activity() {

    companion object {
        const val EXTRA_VTS = "vts"
        /** Play the whole disc with its own menus (VLC dvdnav on a decrypted disc image). */
        const val EXTRA_MENU = "menu"
        const val EXTRA_START_AT = "start_at"
        /** Play a file or a DVD folder / ISO from a USB stick. */
        const val EXTRA_PATH = "path"
        const val EXTRA_PLAYLIST = "playlist"

        /** Does a VLC / disc track name match "العربية" / "الإنجليزية"? */
        fun langMatches(name: String, wanted: String): Boolean {
            val n = name.lowercase()
            return when (wanted) {
                "العربية" -> n.startsWith("العربية") || "arab" in n || "عرب" in n || Regex("\\bara?\\b").containsMatchIn(n)
                "الإنجليزية" -> n.startsWith("الإنجليزية") || "english" in n || Regex("\\beng?\\b").containsMatchIn(n)
                else -> n.startsWith(wanted.lowercase())
            }
        }
    }

    private lateinit var libVlc: LibVLC
    private lateinit var player: MediaPlayer
    private lateinit var title: DiscTitle
    private lateinit var prefs: android.content.SharedPreferences

    private lateinit var overlay: FrameLayout
    private lateinit var playBtn: TextView
    private lateinit var seek: ProgressBar
    private lateinit var timeNow: TextView
    private lateinit var timeLeft: TextView
    private lateinit var nextBtn: TextView
    private lateinit var panel: LinearLayout
    private lateinit var panelTabs: LinearLayout
    private lateinit var panelBody: LinearLayout
    private var panelTab = "audio"
    private lateinit var loading: LinearLayout
    private lateinit var loadingStats: TextView
    private lateinit var loadingLog: TextView
    private lateinit var skipBtn: TextView
    private lateinit var centreRow: LinearLayout
    private lateinit var nextCard: LinearLayout
    private lateinit var nextCardTitle: TextView
    private lateinit var nextPlayNow: TextView
    private lateinit var saver: FrameLayout
    private lateinit var saverImage: ImageView
    private val startedAt = System.currentTimeMillis()

    private var menuMode = false
    /** Playing a file from a USB stick (or the TV's storage). */
    private var filePath: String? = null
    private var playlist: List<String> = emptyList()
    /** VLC is showing a real DVD (menus possible): disc menu mode, ISO or VIDEO_TS folder. */
    private var dvdNav = false
    private val saverDelay get() = AppPrefs.saverMinutes(this) * 60_000L
    /** DVD menus: 0 = VLC dvdnav demuxer on the image fd, 1 = VLC "dvd://" on the image path. */
    private var menuAttempt = 0
    private var rate = 1f
    private var introSkipped = false
    private var learnIntroUntil = 0L
    private var nextShown = false
    private var nextCancelled = false
    private var countdown = 0
    private var externalSubs = false
    /** The text subtitle file now shown (downloaded, translated or re-timed), for timing fixes. */
    private var subFile: java.io.File? = null

    private val handler = Handler(Looper.getMainLooper())
    private val hideOverlay = Runnable {
        if (panel.visibility == View.VISIBLE || !player.isPlaying) return@Runnable
        overlay.animate().alpha(0f).setDuration(250).withEndAction { overlay.visibility = View.GONE }.start()
    }
    private val showSaver = Runnable { if (!player.isPlaying && panel.visibility != View.VISIBLE) startSaver() }
    private val countdownTick = object : Runnable {
        override fun run() {
            if (nextCard.visibility != View.VISIBLE) return
            if (countdown <= 0) { nextTitle()?.let { openTitle(it) }; return }
            nextPlayNow.text = L.s("▶  شغّل الآن ($countdown)", "▶  Play now ($countdown)")
            countdown--
            handler.postDelayed(this, 1000)
        }
    }
    private val ticker = object : Runnable {
        override fun run() {
            DiscSession.playError?.let { msg ->
                DiscSession.playError = null
                if (::player.isInitialized) player.stop()
                AlertDialog.Builder(this@PlayerActivity, R.style.DialogTheme)
                    .setTitle(L.s("القارئ رفض قراءة الفيلم", "The drive refused to read the movie"))
                    .setMessage(msg)
                    .setCancelable(false)
                    .setPositiveButton(L.s("رجوع", "Back")) { _, _ -> finish() }
                    .show()
                return
            }
            val sleep = DiscSession.sleepAt
            if (sleep > 0 && System.currentTimeMillis() >= sleep) { sleepNow(); return }
            updateProgress(); updateLoading(); updateSkipIntro(); updateNextEpisode()
            handler.postDelayed(this, 500)
        }
    }
    private var autoSubsDone = false
    private var resumeAt = 0L
    private var ended = false
    /** Screenshots only: play this URL instead of the disc. */
    private var demoUrl: String? = null

    private fun dp(v: Int) = Ui.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        menuMode = intent.getBooleanExtra(EXTRA_MENU, false)
        filePath = intent.getStringExtra(EXTRA_PATH)
        playlist = intent.getStringArrayExtra(EXTRA_PLAYLIST)?.toList() ?: emptyList()
        val id = intent.getIntExtra(EXTRA_VTS, -1)
        val fp = filePath
        val t = when {
            fp != null -> java.io.File(fp).let { f ->
                DiscTitle(0, listOf(Extent(0, 0)), 0, emptyList(), emptyList(), fileName = f.absolutePath, exactBytes = if (f.isFile) f.length() else 0)
            }
            else -> DiscSession.titles.firstOrNull { it.id == id } ?: if (menuMode) DiscSession.titles.firstOrNull() else null
        }
        demoUrl = intent.getStringExtra("url")
        if (t == null || (fp == null && DiscSession.server == null && demoUrl == null && !menuMode)) { finish(); return }
        dvdNav = menuMode || (fp != null && (java.io.File(fp).isDirectory || java.io.File(fp).extension.lowercase() in FileBrowserActivity.DISC))
        title = t
        prefs = getSharedPreferences("player", 0)
        resumeAt = when {
            menuMode -> 0L
            intent.hasExtra(EXTRA_START_AT) -> intent.getLongExtra(EXTRA_START_AT, 0)
            intent.getBooleanExtra("restart", false) -> 0L
            dvdNav -> 0L
            !intent.hasExtra("restart") && !AppPrefs.autoResume(this) -> 0L
            else -> Resume.get(this, t)
        }
        Ui.fullscreen(window)

        val root = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()); layoutDirection = L.dir }
        val videoLayout = VLCVideoLayout(this)
        root.addView(videoLayout, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        if ((title.audioCd && !menuMode) || (filePath?.let { FileBrowserActivity.kind(java.io.File(it)) } == "audio")) buildAlbumArt(root)
        buildLoading(root)
        buildOverlay(root)
        buildSkipAndNext(root)
        buildPanel(root)
        buildSaver(root)
        setContentView(root)

        DLog.bytesServed = 0
        DLog.readErrors = 0
        DiscSession.playError = null
        DiscSession.scsi?.consecutiveSkips = 0
        DLog.add(if (menuMode) "player: DVD menu mode" else "player: #${t.id} VTS ${t.vts} PGC ${t.pgc}, ${t.extents.size} ranges, ${t.totalSectors} sectors, key @${t.keyStart}")

        libVlc = LibVLC(this, vlcOptions())
        player = MediaPlayer(libVlc)
        player.attachViews(videoLayout, null, true, false)
        player.setEventListener { e ->
            when (e.type) {
                MediaPlayer.Event.Playing -> {
                    loading.visibility = View.GONE
                    if (centreRow.visibility != View.VISIBLE) {
                        centreRow.visibility = View.VISIBLE
                        if (panel.visibility != View.VISIBLE && nextCard.visibility != View.VISIBLE) playBtn.requestFocus()
                    }
                    playBtn.text = "❚❚"
                    handler.removeCallbacks(showSaver)
                    stopSaver()
                    applyLiveSettings()
                    if (resumeAt > 0) {
                        val at = resumeAt; resumeAt = 0
                        seekTo(at)
                    }
                    if (!autoSubsDone) {
                        autoSubsDone = true
                        val off = intent.getStringExtra("subtitle_language") == "إيقاف"
                        if (!menuMode && !off) OnlineSubs.saved(this, title)?.let { f ->
                            externalSubs = player.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(f), true); subFile = f
                            DLog.add("subtitle file loaded: ${f.name} ($externalSubs)")
                        }
                        handler.postDelayed({ autoSelectArabic() }, 2500)
                        if (intent.getBooleanExtra("autosync", false)) handler.postDelayed({ syncSource()?.let { autoSync(it) } }, 12000)
                    }
                    scheduleHide()
                }
                MediaPlayer.Event.Paused -> {
                    playBtn.text = "▶"; showOverlay(false)
                    handler.removeCallbacks(showSaver); if (saverDelay > 0) handler.postDelayed(showSaver, saverDelay)
                }
                MediaPlayer.Event.Buffering -> loading.visibility = if (e.buffering < 100f) View.VISIBLE else View.GONE
                MediaPlayer.Event.EndReached -> {
                    ended = true
                    if (!menuMode) Resume.save(this, title, 0, 0)
                    if (DiscSession.sleepAt == -1L) { sleepNow(); return@setEventListener }
                    val auto = AppPrefs.autoNext(this) || title.audioCd || filePath?.let { FileBrowserActivity.kind(java.io.File(it)) == "audio" } == true
                    if (filePath != null) { nextFile()?.takeIf { auto }?.let { openFile(it) } ?: finish(); return@setEventListener }
                    val next = if (menuMode || !auto) null else nextTitle()
                    if (next != null) openTitle(next) else finish()
                }
                MediaPlayer.Event.EncounteredError -> {
                    DLog.add("VLC: EncounteredError")
                    if (menuMode && menuAttempt == 0) {
                        menuAttempt = 1
                        handler.post { player.stop(); startMedia() }
                        return@setEventListener
                    }
                    Toast.makeText(this, if (menuMode) L.s("تعذّر فتح قائمة القرص، شغّل الفيلم مباشرة", "Couldn't open the disc menu; play the movie directly") else L.s("تعذّر تشغيل الفيلم", "Couldn't play the movie"), Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }
        if (!startMedia()) {
            Toast.makeText(this, L.s("قائمة القرص تحتاج أندرويد 8 أو أحدث", "Disc menus need Android 8 or newer"), Toast.LENGTH_LONG).show()
            finish(); return
        }
        if (!menuMode) showOverlay(true) else overlay.visibility = View.GONE
        handler.post(ticker)
        Snap.schedule(this)
        // Screenshots only: open a panel tab (adb: --es demo_panel chapters).
        if (demoUrl != null) intent.getStringExtra("demo_panel")?.let { tab -> handler.postDelayed({ openPanel(tab) }, 4000) }
    }

    // ------------------------------------------------------------- media

    /** Options that need a new LibVLC: subtitle look and night audio mode. */
    private fun vlcOptions(): ArrayList<String> {
        val o = arrayListOf("--network-caching=3000", "--http-reconnect", "--audio-time-stretch")
        o += "--freetype-rel-fontsize=" + listOf(20, 16, 12, 9)[prefs.getInt("sub_size", 1).coerceIn(0, 3)]
        o += "--freetype-color=" + listOf(0xFFFFFF, 0xFFE34D, 0x7FE8FF)[prefs.getInt("sub_color", 0).coerceIn(0, 2)]
        if (prefs.getBoolean("sub_bg", false)) {
            o += "--freetype-background-opacity=170"; o += "--freetype-background-color=0"; o += "--freetype-outline-thickness=0"
        } else o += "--freetype-outline-thickness=4"
        if (prefs.getBoolean("sub_bold", true)) o += "--freetype-bold"
        if (prefs.getBoolean("night", false)) {
            o += "--audio-filter=compressor"
            o += listOf("--compressor-rms-peak=0.2", "--compressor-attack=25", "--compressor-release=100",
                "--compressor-threshold=-24", "--compressor-ratio=8", "--compressor-knee=2.5", "--compressor-makeup-gain=12")
        }
        return o
    }

    private fun filtersOn() = prefs.getInt("sharp", 0) > 0 || prefs.getBoolean("color", false) || prefs.getInt("deint", 0) != 0

    /** (Re)opens the stream with the picture options that need a restart. */
    private fun startMedia(): Boolean {
        val media = if (menuMode) {
            val path = DiscImage.open(this) ?: return false
            val fd = DiscImage.fileDescriptor
            if (menuAttempt == 0 && fd != null) {
                DLog.add("menu: dvdnav demuxer on fd")
                Media(libVlc, fd).apply { addOption(":demux=dvdnav") }
            } else {
                DLog.add("menu: dvd://$path")
                Media(libVlc, Uri.parse("dvd://$path"))
            }
        } else if (filePath != null) {
            val f = java.io.File(filePath!!)
            if (f.isDirectory) Media(libVlc, Uri.parse("dvd://" + f.absolutePath)) else Media(libVlc, f.absolutePath)
        } else Media(libVlc, Uri.parse(demoUrl ?: DiscSession.server?.urlFor(title) ?: return false))
        media.apply {
            if (demoUrl == null && !menuMode && !title.isFile) addOption(":demux=ps")
            when (prefs.getInt("deint", 0)) {
                1 -> addOption(":deinterlace=0")
                2 -> { addOption(":deinterlace=1"); addOption(":deinterlace-mode=yadif2x") }
                else -> addOption(":deinterlace=-1")
            }
            val filters = mutableListOf<String>()
            val sharp = prefs.getInt("sharp", 0)
            if (sharp > 0) { filters += "sharpen"; addOption(":sharpen-sigma=${if (sharp == 1) "0.03" else "0.08"}") }
            if (prefs.getBoolean("color", false)) {
                filters += "adjust"
                addOption(":contrast=1.08"); addOption(":saturation=1.25"); addOption(":brightness=1.02")
            }
            if (filters.isNotEmpty()) addOption(":video-filter=" + filters.joinToString(":"))
            // Filters and software deinterlacing need decoded frames: use the CPU decoder (cheap for DVD).
            setHWDecoderEnabled(!filtersOn(), false)
        }
        player.media = media
        media.release()
        player.play()
        return true
    }

    private fun restartMedia() {
        if (menuMode) { relaunch(); return }
        resumeAt = currentMs()
        loading.visibility = View.VISIBLE
        player.stop()
        startMedia()
    }

    /** Recreates the player (needed for subtitle look and night mode), continuing where it was. */
    private fun relaunch() {
        val at = currentMs()
        if (!menuMode && !ended) Resume.save(this, title, at, lengthMs())
        ended = true
        startActivity(Intent(intent).putExtra(EXTRA_START_AT, at).putExtra("restart", false))
        finish()
        overridePendingTransition(0, 0)
    }

    /** Settings that apply instantly. */
    private fun applyLiveSettings() {
        player.videoScale = when (prefs.getInt("aspect", 0)) {
            1 -> MediaPlayer.ScaleType.SURFACE_FILL
            2 -> MediaPlayer.ScaleType.SURFACE_16_9
            3 -> MediaPlayer.ScaleType.SURFACE_4_3
            else -> MediaPlayer.ScaleType.SURFACE_BEST_FIT
        }
        player.setVolume(prefs.getInt("volume", 100))
        player.setAudioDelay(prefs.getLong("adelay", 0) * 1000)
        player.setSpuDelay(prefs.getLong("sdelay", 0) * 1000)
        if (player.rate != rate) player.rate = rate
    }

    // ---------------------------------------------------------------- UI

    private fun buildLoading(root: FrameLayout) {
        val c = this
        loadingStats = Ui.text(c, "", 15f, Ui.SUB).apply { gravity = Gravity.CENTER }
        loadingLog = Ui.text(c, "", 12f, Ui.SUB).apply {
            typeface = Typeface.MONOSPACE
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = Gravity.START
        }
        loading = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(40), 0, dp(40), 0)
            addView(ProgressBar(c).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(Ui.ACCENT)
            }, LinearLayout.LayoutParams(dp(64), dp(64)))
            addView(Ui.text(c, if (menuMode) L.s("جاري فتح قائمة القرص…", "Opening the disc menu…") else L.s("جاري تحميل الفيلم…", "Loading the movie…"), 20f, Ui.TEXT, true).apply { gravity = Gravity.CENTER; setPadding(0, dp(12), 0, dp(6)) },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(loadingStats, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(loadingLog, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) })
        }
        root.addView(loading, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
    }

    /** Audio CD: album cover and track name instead of a black screen. */
    private fun buildAlbumArt(root: FrameLayout) {
        val c = this
        val cover = if (filePath != null) null else DiscSession.poster
        val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        val img = ImageView(c).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = Ui.rounded(c, Ui.CARD, 16)
            clipToOutline = true
            cover?.let { setImageBitmap(it) }
        }
        if (cover == null) box.addView(Ui.text(c, "🎵", 120f).apply { gravity = Gravity.CENTER })
        else box.addView(img, LinearLayout.LayoutParams(dp(300), dp(300)))
        box.addView(Ui.text(c, title.displayName, 30f, bold = true).apply { gravity = Gravity.CENTER; setPadding(0, dp(24), 0, 0) },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val sub = if (filePath != null) java.io.File(filePath!!).parentFile?.name.orEmpty()
            else listOf(DiscSession.artist, DiscSession.displayTitle).filter { it.isNotBlank() }.joinToString("  ·  ")
        if (sub.isNotBlank()) box.addView(Ui.text(c, sub, 18f, Ui.SUB).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        (if (filePath != null) null else DiscSession.backdrop)?.let { b ->
            root.addView(ImageView(c).apply { setImageBitmap(b); scaleType = ImageView.ScaleType.CENTER_CROP; alpha = 0.25f },
                FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        root.addView(box, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { bottomMargin = dp(120) })
    }

    /** Round or pill button that turns white when focused. */
    private fun ctrl(label: String, sizeSp: Float, round: Int, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = sizeSp
        typeface = Ui.font(context, true)
        gravity = Gravity.CENTER
        setTextColor(Ui.TEXT)
        isFocusable = true
        isClickable = true
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), Ui.rounded(context, Ui.ACCENT, round))
            addState(intArrayOf(), Ui.rounded(context, Ui.GLASS_FOCUS, round))
        }
        setOnFocusChangeListener { v, has ->
            (v as TextView).setTextColor(if (has) Ui.ON_ACCENT else Ui.TEXT)
            v.animate().scaleX(if (has) 1.12f else 1f).scaleY(if (has) 1.12f else 1f).setDuration(120).start()
        }
        setOnClickListener { onClick(); scheduleHide() }
    }

    private fun hasChapters() = menuMode || title.chapters.size >= 2 || title.isFile

    private fun buildOverlay(root: FrameLayout) {
        val c = this
        overlay = FrameLayout(c)
        overlay.addView(View(c).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xCC000000.toInt(), 0x00000000))
        }, FrameLayout.LayoutParams(MATCH_PARENT, dp(160), Gravity.TOP))
        overlay.addView(View(c).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xEE000000.toInt(), 0x00000000))
        }, FrameLayout.LayoutParams(MATCH_PARENT, dp(260), Gravity.BOTTOM))

        val top = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(48), dp(28), dp(48), 0) }
        val label = if (filePath != null) java.io.File(filePath!!).parentFile?.name.orEmpty()
            else DiscSession.displayTitle.ifBlank { DiscSession.label.replace('_', ' ') }
        top.addView(Ui.text(c, if (menuMode) L.s("قائمة القرص", "Disc menu") else title.displayName, 26f, bold = true))
        if (label.isNotBlank()) top.addView(Ui.text(c, label, 16f, Ui.SUB))
        overlay.addView(top, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))

        overlay.clipChildren = false
        val centre = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            clipChildren = false; clipToPadding = false
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val back10 = ctrl("↺\n10", 20f, 50) { seekBy(-10_000) }
        playBtn = ctrl("▶", 44f, 70) { togglePause() }.apply {
            // The main control is always amber; focus brightens it and adds a white ring.
            setTextColor(Ui.ON_ACCENT)
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), Ui.rounded(context, Ui.ACCENT_BRIGHT, 70, Ui.TEXT, 3))
                addState(intArrayOf(), Ui.rounded(context, Ui.ACCENT, 70))
            }
            setOnFocusChangeListener { v, has -> v.animate().scaleX(if (has) 1.12f else 1f).scaleY(if (has) 1.12f else 1f).setDuration(120).start() }
        }
        val fwd10 = ctrl("↻\n10", 20f, 50) { seekBy(10_000) }
        centre.addView(back10, LinearLayout.LayoutParams(dp(96), dp(96)))
        centre.addView(playBtn, LinearLayout.LayoutParams(dp(136), dp(136)).apply { marginStart = dp(56); marginEnd = dp(56) })
        centre.addView(fwd10, LinearLayout.LayoutParams(dp(96), dp(96)))
        centreRow = centre
        overlay.addView(centre, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))

        val bottom = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(48), 0, dp(48), dp(30)); clipChildren = false; clipToPadding = false }
        val seekRow = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        timeNow = Ui.text(c, "0:00", 17f, bold = true)
        seek = ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(Ui.ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(0x40FFFFFF)
            isFocusable = true
            setOnFocusChangeListener { v, has -> v.scaleY = if (has) 1.8f else 1f }
            setOnKeyListener { _, code, ev ->
                if (ev.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (code) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> { seekBy(if (ev.repeatCount > 3) -60_000 else -10_000); true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { seekBy(if (ev.repeatCount > 3) 60_000 else 10_000); true }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { togglePause(); true }
                    else -> false
                }
            }
        }
        timeLeft = Ui.text(c, "", 17f, Ui.SUB, true)
        seekRow.addView(timeNow)
        seekRow.addView(seek, LinearLayout.LayoutParams(0, dp(8), 1f).apply { marginStart = dp(18); marginEnd = dp(18) })
        seekRow.addView(timeLeft)
        bottom.addView(seekRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Room around the pills so the focused one (scaled 1.12) is never cut by the scroll view's edges.
        val actions = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(12)); clipChildren = false; clipToPadding = false }
        val scroller = HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; clipToPadding = false; clipChildren = false }
        scroller.addView(actions)
        fun action(text: String, onClick: () -> Unit) = ctrl(Ui.clean(text), 17f, 30, onClick).apply {
            setPadding(dp(26), dp(12), dp(26), dp(12))
        }.also { actions.addView(it, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(16) }) }
        if (menuMode) action(L.s("🏠  قائمة القرص", "🏠  Disc menu")) { goToDiscMenu() }
        action(L.s("💬  الصوت والترجمة", "💬  Audio & subtitles")) { openPanel("audio") }
        if (hasChapters()) action(L.s("📑  الفصول", "📑  Chapters")) { openPanel("chapters") }
        action(L.s("✨  جودة الصورة", "✨  Picture")) { openPanel("picture") }
        action(L.s("⏱  التشغيل", "⏱  Playback")) { openPanel("playback") }
        if (!menuMode && filePath == null && DiscSession.titles.count { it.episode > 0 } > 1) action(L.s("☰  الحلقات", "☰  Episodes")) { openPanel("episodes") }
        if (!menuMode && filePath == null && title.audioCd) action(L.s("🎵  المقاطع", "🎵  Tracks")) { openPanel("tracks") }
        if (filePath != null && playlist.size > 1) action(L.s("☰  الملفات", "☰  Files")) { openPanel("files") }
        nextBtn = action(if (title.audioCd) L.s("⏭  المقطع التالي", "⏭  Next track") else L.s("⏭  التالي", "⏭  Next")) { if (filePath != null) nextFile()?.let { openFile(it) } else nextTitle()?.let { openTitle(it) } }
        nextBtn.visibility = if (nextTitle() != null || nextFile() != null) View.VISIBLE else View.GONE
        bottom.addView(scroller, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        overlay.addView(bottom, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))

        root.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    /** "Skip intro" button and the "next episode in 10" card, both bottom corner like streaming apps. */
    private fun buildSkipAndNext(root: FrameLayout) {
        val c = this
        skipBtn = ctrl(L.s("⏩  تخطي المقدمة", "⏩  Skip intro"), 19f, 12) { skipIntro() }.apply {
            setPadding(dp(30), dp(14), dp(30), dp(14))
            visibility = View.GONE
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), Ui.rounded(context, Ui.ACCENT, 12))
                addState(intArrayOf(), Ui.rounded(context, 0xE6151922.toInt(), 12, Ui.LINE, 1))
            }
        }
        root.addView(skipBtn, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
            marginStart = dp(48); bottomMargin = dp(150)
        })

        nextCard = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(26), dp(20), dp(26), dp(20))
            background = Ui.rounded(c, 0xF0151922.toInt(), 16, Ui.LINE, 1)
            visibility = View.GONE
            elevation = dp(16).toFloat()
        }
        nextCard.addView(Ui.text(c, L.s("الحلقة التالية", "Next episode"), 15f, Ui.SUB, true))
        nextCardTitle = Ui.text(c, "", 24f, bold = true)
        nextCard.addView(nextCardTitle, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { bottomMargin = dp(14) })
        nextCard.clipChildren = false; nextCard.clipToPadding = false
        val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false; clipToPadding = false; setPadding(dp(6), dp(6), dp(6), dp(6)) }
        nextPlayNow = ctrl(L.s("▶  شغّل الآن", "▶  Play now"), 17f, 10) { nextTitle()?.let { openTitle(it) } }.apply { setPadding(dp(22), dp(10), dp(22), dp(10)) }
        row.addView(nextPlayNow)
        row.addView(ctrl(L.s("إلغاء", "Cancel"), 17f, 10) { cancelNextEpisode() }.apply { setPadding(dp(22), dp(10), dp(22), dp(10)) },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(14) })
        nextCard.addView(row)
        root.addView(nextCard, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
            marginStart = dp(48); bottomMargin = dp(150)
        })
    }

    /** Paused for a while: dimmed artwork that slowly drifts, like a TV screensaver. */
    private fun buildSaver(root: FrameLayout) {
        val c = this
        saver = FrameLayout(c).apply { setBackgroundColor(0xF0000000.toInt()); visibility = View.GONE; elevation = dp(30).toFloat() }
        saverImage = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; alpha = 0.55f }
        saver.addView(saverImage, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        saver.addView(View(c).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xF0000000.toInt(), 0x00000000))
        }, FrameLayout.LayoutParams(MATCH_PARENT, dp(300), Gravity.BOTTOM))
        val texts = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(60), 0, dp(60), dp(50)) }
        texts.addView(Ui.text(c, if (filePath != null) title.displayName else DiscSession.displayTitle.ifBlank { title.displayName }, 34f, bold = true))
        texts.addView(Ui.text(c, L.s("⏸  متوقف مؤقتاً — اضغط أي زر للمتابعة", "⏸  Paused — press any button to continue"), 18f, Ui.SUB))
        saver.addView(texts, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        root.addView(saver, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    private fun startSaver() {
        saverImage.setImageBitmap(if (filePath != null) null else DiscSession.backdrop ?: DiscSession.poster)
        saver.alpha = 0f
        saver.visibility = View.VISIBLE
        saver.animate().alpha(1f).setDuration(1200).start()
        drift(true)
    }

    private fun drift(out: Boolean) {
        if (saver.visibility != View.VISIBLE) return
        saverImage.animate().scaleX(if (out) 1.18f else 1.02f).scaleY(if (out) 1.18f else 1.02f)
            .translationX(if (out) -dp(40).toFloat() else dp(30).toFloat()).setDuration(25_000)
            .withEndAction { drift(!out) }.start()
    }

    private fun stopSaver() {
        if (!::saver.isInitialized || saver.visibility != View.VISIBLE) return
        saverImage.animate().cancel()
        saver.visibility = View.GONE
    }

    private fun buildPanel(root: FrameLayout) {
        val c = this
        panel = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xF511141B.toInt())
            setPadding(dp(32), dp(36), dp(32), dp(24))
            visibility = View.GONE
            elevation = dp(20).toFloat()
        }
        panelTabs = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
        val tabScroll = HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false }
        tabScroll.addView(panelTabs)
        panel.addView(tabScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val scroll = ScrollView(c).apply { isFillViewport = true }
        panelBody = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(18), 0, dp(18)) }
        scroll.addView(panelBody)
        panel.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        panel.addView(Ui.text(c, L.s("رجوع: إغلاق", "Back: close"), 13f, Ui.SUB), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        root.addView(panel, FrameLayout.LayoutParams(dp(480), MATCH_PARENT, Gravity.START))
    }

    // ------------------------------------------------------------- panel

    private fun tabs(): List<Pair<String, String>> {
        val t = mutableListOf("audio" to L.s("الصوت", "Audio"), "subs" to L.s("الترجمة", "Subtitles"))
        if (hasChapters()) t += "chapters" to L.s("الفصول", "Chapters")
        t += "picture" to L.s("الصورة", "Picture")
        t += "playback" to L.s("التشغيل", "Playback")
        if (!menuMode && filePath == null && DiscSession.titles.count { it.episode > 0 } > 1) t += "episodes" to L.s("الحلقات", "Episodes")
        if (!menuMode && filePath == null && title.audioCd) t += "tracks" to L.s("المقاطع", "Tracks")
        if (filePath != null && playlist.size > 1) t += "files" to L.s("الملفات", "Files")
        return t
    }

    private fun openPanel(tab: String) {
        panelTab = tab
        handler.removeCallbacks(hideOverlay)
        panel.visibility = View.VISIBLE
        panel.translationX = dp(480).toFloat()
        panel.animate().translationX(0f).setDuration(220).start()
        renderPanel()
    }

    private fun closePanel() {
        panel.animate().translationX(dp(480).toFloat()).setDuration(180).withEndAction { panel.visibility = View.GONE }.start()
        playBtn.requestFocus()
        scheduleHide()
    }

    private fun renderPanel(focusFirst: Boolean = true) {
        panelTabs.removeAllViews()
        tabs().forEachIndexed { i, (id, name) ->
            panelTabs.addView(TextView(this).apply {
                text = name
                textSize = 17f
                typeface = Ui.font(context, true)
                setTextColor(if (id == panelTab) Ui.ACCENT else Ui.SUB)
                setPadding(dp(12), dp(8), dp(12), dp(10))
                isFocusable = true
                background = android.graphics.drawable.StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_focused), Ui.rounded(context, Ui.CARD_FOCUS, 10, Ui.ACCENT, 2))
                    addState(intArrayOf(), Ui.rounded(context, if (id == panelTab) 0x29F5B83D else 0, 10))
                }
                setOnClickListener { panelTab = id; renderPanel(false); panelTabs.getChildAt(i)?.requestFocus() }
            })
        }
        panelBody.removeAllViews()
        when (panelTab) {
            "audio" -> audioTab()
            "subs" -> subsTab()
            "chapters" -> chaptersTab()
            "picture" -> pictureTab()
            "playback" -> playbackTab()
            "episodes" -> episodesTab()
            "tracks" -> tracksTab()
            "files" -> filesTab()
        }
        if (focusFirst) panelBody.post { firstFocusable(panelBody)?.requestFocus() }
    }

    private fun firstFocusable(g: LinearLayout): View? {
        for (i in 0 until g.childCount) {
            val v = g.getChildAt(i)
            if (v.isFocusable && v.tag == "sel") return v
        }
        for (i in 0 until g.childCount) if (g.getChildAt(i).isFocusable) return g.getChildAt(i)
        return null
    }

    private fun section(name: String) {
        panelBody.addView(Ui.text(this, name, 14f, Ui.SUB, true).apply { setPadding(dp(8), dp(16), 0, dp(6)) })
    }

    private fun note(text: String) {
        panelBody.addView(Ui.text(this, text, 13f, Ui.SUB).apply { setPadding(dp(14), 0, dp(14), dp(4)) })
    }

    private fun item(label: String, selected: Boolean, onClick: () -> Unit) {
        val normalColor = if (selected) Ui.ACCENT else Ui.TEXT_SOFT
        val v = TextView(this).apply {
            text = (if (selected) "✓   " else "      ") + label
            textSize = 19f
            setTextColor(normalColor)
            typeface = Ui.font(context, selected)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            isFocusable = true
            isClickable = true
            tag = if (selected) "sel" else null
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), Ui.rounded(context, Ui.ACCENT, 10))
                addState(intArrayOf(), Ui.rounded(context, 0, 10))
            }
            setOnFocusChangeListener { tv, has -> (tv as TextView).setTextColor(if (has) Ui.ON_ACCENT else normalColor) }
        }
        v.setOnClickListener {
            onClick()
            if (isFinishing) return@setOnClickListener
            val idx = panelBody.indexOfChild(v)
            renderPanel(false)
            panelBody.getChildAt(idx)?.requestFocus()
        }
        panelBody.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun delayItems(key: String) {
        val cur = prefs.getLong(key, 0)
        for (ms in listOf(-500L, -250L, 0L, 250L, 500L)) {
            val name = if (ms == 0L) L.s("بدون تأخير", "No delay") else "${if (ms > 0) "+" else ""}$ms ms"
            item(name, cur == ms) { prefs.edit().putLong(key, ms).apply(); applyLiveSettings() }
        }
    }

    private fun audioTab() {
        section(L.s("لغة الصوت", "Audio language"))
        val cur = player.audioTrack
        val choices = audioChoices()
        if (choices.isEmpty()) panelBody.addView(Ui.text(this, L.s("      لحظات… يتعرّف على المسارات", "      One moment… reading the tracks"), 16f, Ui.SUB))
        choices.forEach { (id, name) -> item(L.lang(name), id == cur) { player.setAudioTrack(id) } }
        section(L.s("الوضع الليلي", "Night mode"))
        val night = prefs.getBoolean("night", false)
        item(L.s("إيقاف", "Off"), !night) { if (night) { prefs.edit().putBoolean("night", false).apply(); relaunch() } }
        item(L.s("تشغيل — يخفض الانفجارات ويوضّح الحوار", "On — softer explosions, clearer dialogue"), night) { if (!night) { prefs.edit().putBoolean("night", true).apply(); relaunch() } }
        section(L.s("مستوى الصوت", "Volume"))
        val vol = prefs.getInt("volume", 100)
        listOf(100 to L.s("عادي", "Normal"), 150 to L.s("تعزيز", "Boost"), 200 to L.s("أقصى تعزيز", "Max boost")).forEach { (v, n) ->
            item(n, vol == v) { prefs.edit().putInt("volume", v).apply(); applyLiveSettings() }
        }
        section(L.s("مزامنة الصوت مع الصورة", "Audio sync"))
        delayItems("adelay")
    }

    private fun searchName(): String = when {
        filePath != null -> cleanFileName(title.displayName)
        title.isFile && !title.audioCd -> title.displayName
        else -> DiscSession.displayTitle.ifBlank {
            MovieLookup.savedName(this, DiscSession.label) ?: MovieLookup.cleanLabel(DiscSession.label) ?: DiscSession.label.replace('_', ' ')
        }
    }

    /** "The.Matrix.1999.1080p.BluRay.x264" -> "The Matrix 1999" */
    private fun cleanFileName(n: String): String {
        var s = n.replace(Regex("[._]+"), " ").replace(Regex("\\[[^]]*]|\\([^)]*\\)"), " ")
        val cut = Regex("(?i)\\b(19|20)\\d{2}\\b|\\b(480p|576p|720p|1080p|2160p|4k|bluray|brrip|bdrip|web-?dl|webrip|hdtv|dvdrip|x264|x265|hevc|h264|aac|ac3|dts|s\\d{1,2}e\\d{1,2})\\b").find(s)
        if (cut != null) s = s.substring(0, cut.range.last + 1).let { if (cut.value.matches(Regex("(19|20)\\d{2}"))) it else s.substring(0, cut.range.first) }
        return s.replace(Regex("\\s+"), " ").trim().ifBlank { n }
    }

    private fun subsTab() {
        section(L.s("الترجمة", "Subtitles"))
        val cur = player.spuTrack
        subChoices().forEach { (id, name) -> item(L.lang(name), id == cur) { player.setSpuTrack(id) } }
        if (!menuMode) {
            section(L.s("من الإنترنت (OpenSubtitles)", "Online (OpenSubtitles)"))
            val apply: (java.io.File) -> Unit = { f ->
                externalSubs = player.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(f), true); subFile = f
                Toast.makeText(this, if (externalSubs) L.s("تم تحميل الترجمة ✓", "Subtitles loaded ✓") else L.s("تعذّر تشغيل ملف الترجمة", "Couldn't load the subtitle file"), Toast.LENGTH_LONG).show()
                if (panel.visibility == View.VISIBLE) renderPanel(false)
            }
            item(L.s("⇩  تحميل ترجمة عربية", "⇩  Download Arabic subtitles"), false) { OnlineSubs.pick(this, searchName(), "ar", title, video = videoFile(), done = apply) }
            item(L.s("⇩  تحميل ترجمة إنجليزية", "⇩  Download English subtitles"), false) { OnlineSubs.pick(this, searchName(), "en", title, video = videoFile(), done = apply) }
            section(L.s("ترجمة عربية تلقائية", "Automatic Arabic"))
            note(L.s("يترجم ملف الترجمة الإنجليزي (بجانب الفيلم أو المحمّل) إلى العربي، ولو ما فيه يحمّل الإنجليزي ويترجمه. ترجمات DVD الأصلية صور فما تنترجم.",
                "Translates the English subtitle file (next to the film or downloaded) into Arabic; if there is none it downloads English first. Original DVD subtitles are pictures and can't be translated."))
            item(L.s("✨  ترجم الترجمة إلى العربي الآن", "✨  Translate subtitles to Arabic now"), false) { autoTranslate() }
            val autoTr = prefs.getBoolean("auto_tr", true)
            item(L.s("ترجمة تلقائية لما ما يكون فيه عربي: تشغيل", "Translate automatically when there's no Arabic: on"), autoTr) { prefs.edit().putBoolean("auto_tr", true).apply(); renderPanel(false) }
            item(L.s("ترجمة تلقائية لما ما يكون فيه عربي: إيقاف", "Translate automatically when there's no Arabic: off"), !autoTr) { prefs.edit().putBoolean("auto_tr", false).apply(); renderPanel(false) }
            if (OnlineSubs.saved(this, title) != null) item(L.s("✕  إزالة الترجمة المحمّلة (من المرة القادمة)", "✕  Remove downloaded subtitles (from next time)"), false) {
                OnlineSubs.forget(this, title); player.setSpuTrack(-1)
            }
        }
        section(L.s("مزامنة الترجمة", "Subtitle sync"))
        val syncSrc = syncSource()
        if (syncSrc != null) {
            if (videoFile() != null) item(L.s("🎯  مزامنة تلقائية بالصوت", "🎯  Automatic sync from the sound"), false) { autoSync(syncSrc) }
            item(L.s("⏱  مزامنة سريعة: أختار الجملة وأضغط لما تنقال", "⏱  Quick sync: pick a line, press when it's spoken"), false) { quickSync(syncSrc) }
        } else note(L.s("المزامنة التلقائية والسريعة تحتاج ملف ترجمة نصي (محمّل أو بجانب الفيلم).", "Automatic and quick sync need a text subtitle file (downloaded or next to the film)."))
        delayItems("sdelay")
        section(L.s("حجم الترجمة", "Subtitle size"))
        note(L.s("للترجمات النصية المحمّلة. ترجمات DVD الأصلية صور ثابتة الحجم.", "For downloaded text subtitles. Original DVD subtitles are fixed-size pictures."))
        val size = prefs.getInt("sub_size", 1)
        listOf(L.s("صغير", "Small"), L.s("عادي", "Normal"), L.s("كبير", "Large"), L.s("كبير جداً", "Extra large")).forEachIndexed { i, n ->
            item(n, size == i) { if (size != i) { prefs.edit().putInt("sub_size", i).apply(); relaunch() } }
        }
        section(L.s("لون الترجمة", "Subtitle colour"))
        val color = prefs.getInt("sub_color", 0)
        listOf(L.s("أبيض", "White"), L.s("أصفر", "Yellow"), L.s("سماوي", "Cyan")).forEachIndexed { i, n ->
            item(n, color == i) { if (color != i) { prefs.edit().putInt("sub_color", i).apply(); relaunch() } }
        }
        section(L.s("خلفية الترجمة", "Subtitle background"))
        val bg = prefs.getBoolean("sub_bg", false)
        item(L.s("حدود سوداء", "Black outline"), !bg) { if (bg) { prefs.edit().putBoolean("sub_bg", false).apply(); relaunch() } }
        item(L.s("شريط داكن خلف الكلام", "Dark box behind the text"), bg) { if (!bg) { prefs.edit().putBoolean("sub_bg", true).apply(); relaunch() } }
        section(L.s("سماكة الخط", "Font weight"))
        val bold = prefs.getBoolean("sub_bold", true)
        item(L.s("عريض", "Bold"), bold) { if (!bold) { prefs.edit().putBoolean("sub_bold", true).apply(); relaunch() } }
        item(L.s("عادي", "Normal"), !bold) { if (bold) { prefs.edit().putBoolean("sub_bold", false).apply(); relaunch() } }
    }

    // ---------------------------------------------------------- chapters

    private class ChapterItem(val label: String, val current: Boolean, val go: () -> Unit)

    private fun chapterItems(): List<ChapterItem> {
        val ifo = title.chapters
        if (!menuMode && ifo.size >= 2 && title.sizeBytes > 0) {
            val at = (player.position * title.sizeBytes).toLong()
            val cur = ifo.lastOrNull { it.byteOffset <= at + 2048 }
            return ifo.map { ch ->
                ChapterItem(L.s("الفصل", "Chapter") + " ${ch.number}   ·   ${Ui.formatTime(ch.timeMs).replace("--:--", "00:00")}", ch === cur) {
                    player.position = (ch.byteOffset.toFloat() / title.sizeBytes).coerceIn(0f, 0.999f)
                    learnIntroUntil = 0
                }
            }
        }
        val vlc = player.getChapters(-1) ?: return emptyList()
        val cur = player.chapter
        return vlc.mapIndexed { i, ch ->
            val name = ch.name?.takeIf { it.isNotBlank() && !it.startsWith("Chapter", true) } ?: (L.s("الفصل", "Chapter") + " ${i + 1}")
            ChapterItem("$name   ·   ${Ui.formatTime(ch.timeOffset).replace("--:--", "00:00")}", i == cur) { player.chapter = i }
        }
    }

    private fun chaptersTab() {
        section(L.s("الفصول", "Chapters"))
        val list = chapterItems()
        if (list.isEmpty()) panelBody.addView(Ui.text(this, L.s("      ما فيه فصول في هذا العنوان", "      This title has no chapters"), 16f, Ui.SUB))
        list.forEach { item(it.label, it.current, it.go) }
        note(L.s("زر القناة ▲▼ في الريموت ينقلك للفصل التالي أو السابق.", "The channel ▲▼ buttons on the remote jump to the next or previous chapter."))
    }

    private fun stepChapter(delta: Int) {
        val list = chapterItems()
        if (list.isEmpty()) return
        val cur = list.indexOfFirst { it.current }.coerceAtLeast(0)
        list.getOrNull((cur + delta).coerceIn(0, list.size - 1))?.go?.invoke()
        showOverlay(false)
    }

    // --------------------------------------------------------- playback

    private fun playbackTab() {
        section(L.s("سرعة التشغيل", "Playback speed"))
        listOf(0.75f to "0.75×", 1f to L.s("عادية 1×", "Normal 1×"), 1.25f to "1.25×", 1.5f to "1.5×", 2f to "2×").forEach { (v, n) ->
            item(n, rate == v) { rate = v; player.rate = v }
        }
        section(L.s("مؤقت النوم", "Sleep timer"))
        val s = DiscSession.sleepAt
        val left = if (s > 0) ((s - System.currentTimeMillis()) / 60_000).coerceAtLeast(0).plus(1).let { m -> L.s(" (متبقي $m د)", " ($m min left)") } else ""
        item(L.s("إيقاف", "Off"), s == 0L) { DiscSession.sleepAt = 0 }
        listOf(15, 30, 45, 60, 90, 120).forEach { m ->
            item(L.s("بعد $m دقيقة", "In $m minutes"), false) {
                DiscSession.sleepAt = System.currentTimeMillis() + m * 60_000L
                Toast.makeText(this, L.s("بيتوقف التشغيل بعد $m دقيقة", "Playback will stop in $m minutes"), Toast.LENGTH_SHORT).show()
            }
        }
        item(L.s("نهاية هذا العنوان", "End of this title"), s == -1L) { DiscSession.sleepAt = -1 }
        if (left.isNotEmpty()) note(L.s("المؤقت شغّال", "Timer running") + left)
        if (title.episode > 0) {
            section(L.s("المقدمة", "Intro"))
            val key = "intro_" + DiscSession.label
            val saved = prefs.getLong(key, 0)
            item(if (saved > 0) L.s("نهاية المقدمة عند ${Ui.formatTime(saved)}", "Intro ends at ${Ui.formatTime(saved)}") else L.s("تلقائي (من الفصول)", "Automatic (from chapters)"), saved <= 0) {}
            item(L.s("المقدمة تنتهي هنا", "The intro ends here") + " (${Ui.formatTime(currentMs())})", false) {
                prefs.edit().putLong(key, currentMs()).apply()
                Toast.makeText(this, L.s("تم. زر «تخطي المقدمة» بيقفز لهنا في كل الحلقات", "Done. “Skip intro” will jump here in every episode"), Toast.LENGTH_LONG).show()
            }
            if (saved > 0) item(L.s("مسح الوقت المحفوظ", "Clear the saved time"), false) { prefs.edit().remove(key).apply() }
        }
    }

    private fun pictureTab() {
        section(L.s("أبعاد الصورة", "Aspect ratio"))
        val asp = prefs.getInt("aspect", 0)
        listOf(L.s("تلقائي", "Automatic"), L.s("ملء الشاشة", "Fill screen"), "16:9", "4:3").forEachIndexed { i, n ->
            item(n, asp == i) { prefs.edit().putInt("aspect", i).apply(); applyLiveSettings() }
        }
        section(L.s("إزالة الخطوط المتعرجة (Deinterlace)", "Deinterlace"))
        val de = prefs.getInt("deint", 0)
        listOf(L.s("تلقائي", "Automatic"), L.s("إيقاف", "Off"), L.s("جودة عالية (أنعم حركة)", "High quality (smoother motion)")).forEachIndexed { i, n ->
            item(n, de == i) { if (de != i) { prefs.edit().putInt("deint", i).apply(); restartMedia() } }
        }
        section(L.s("حدة الصورة", "Sharpness"))
        val sh = prefs.getInt("sharp", 0)
        listOf(L.s("إيقاف", "Off"), L.s("خفيفة", "Light"), L.s("قوية", "Strong")).forEachIndexed { i, n ->
            item(n, sh == i) { if (sh != i) { prefs.edit().putInt("sharp", i).apply(); restartMedia() } }
        }
        section(L.s("تحسين الألوان", "Colour enhancement"))
        val col = prefs.getBoolean("color", false)
        item(L.s("إيقاف", "Off"), !col) { if (col) { prefs.edit().putBoolean("color", false).apply(); restartMedia() } }
        item(L.s("ألوان أقوى", "Richer colours"), col) { if (!col) { prefs.edit().putBoolean("color", true).apply(); restartMedia() } }
    }

    private fun episodesTab() {
        section(DiscSession.displayTitle.ifBlank { DiscSession.label.replace('_', ' ') })
        DiscSession.titles.filter { it.episode > 0 }.forEach { t ->
            item("${t.displayName}   ·   ${Ui.formatTime(t.durationMs)}", t.id == title.id) { if (t.id != title.id) openTitle(t) }
        }
    }

    private fun tracksTab() {
        section(listOf(DiscSession.displayTitle, DiscSession.artist).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "Audio CD" })
        DiscSession.titles.filter { it.audioCd }.forEach { t ->
            item("%02d. %s   ·   %s".f(t.id, t.displayName, Ui.formatTime(t.durationMs)), t.id == title.id) { if (t.id != title.id) openTitle(t) }
        }
    }

    private fun filesTab() {
        section(java.io.File(filePath ?: "").parentFile?.name ?: "")
        playlist.forEach { p ->
            val f = java.io.File(p)
            item(f.nameWithoutExtension, p == filePath) { if (p != filePath) openFile(p) }
        }
    }

    private fun nextFile(): String? {
        val i = playlist.indexOf(filePath)
        return if (i >= 0) playlist.getOrNull(i + 1) else null
    }

    private fun openFile(p: String) {
        if (!ended) Resume.save(this, title, currentMs(), lengthMs())
        ended = true
        handler.removeCallbacks(countdownTick)
        startActivity(Intent(this, PlayerActivity::class.java).putExtra(EXTRA_PATH, p).putExtra(EXTRA_PLAYLIST, playlist.toTypedArray()))
        finish()
    }

    // ------------------------------------------------- intro / next episode

    /** Intro found by comparing the episodes' sound (files only): start and end. */
    private fun detectedIntro(): Pair<Long, Long>? = filePath?.let { SeriesTools.introFor(this, java.io.File(it)) }

    private fun introTarget(): Pair<Long, Chapter?>? {
        detectedIntro()?.let { return it.second to null }
        val saved = prefs.getLong("intro_" + DiscSession.label, 0)
        if (saved > 0) return saved to null
        title.chapters.firstOrNull { it.number >= 2 && it.timeMs in 20_000L..300_000L }?.let { return it.timeMs to it }
        return 90_000L to null
    }

    private fun updateSkipIntro() {
        if (!::player.isInitialized) return
        val now = currentMs()
        val detected = detectedIntro()
        val target = if (menuMode || (title.episode <= 0 && detected == null) || introSkipped || !AppPrefs.skipIntro(this)) null else introTarget()
        val from = detected?.let { (it.first - 2_000).coerceAtLeast(2_000) } ?: 4_000L
        val until = detected?.let { it.second - 3_000 } ?: target?.let { minOf(240_000L, it.first - 3_000) } ?: 0L
        val show = target != null && player.isPlaying && now in from..until &&
            nextCard.visibility != View.VISIBLE && panel.visibility != View.VISIBLE
        if (show && skipBtn.visibility != View.VISIBLE) {
            skipBtn.visibility = View.VISIBLE
            if (overlay.visibility != View.VISIBLE) skipBtn.requestFocus()
        } else if (!show && skipBtn.visibility == View.VISIBLE) skipBtn.visibility = View.GONE
    }

    private fun skipIntro() {
        val (ms, chapter) = introTarget() ?: return
        introSkipped = true
        skipBtn.visibility = View.GONE
        if (chapter != null && title.sizeBytes > 0) player.position = (chapter.byteOffset.toFloat() / title.sizeBytes).coerceIn(0f, 0.999f)
        else seekTo(ms)
        // Guessed position: if the viewer corrects it right away, remember where the intro really ends.
        if (chapter == null && detectedIntro() == null && prefs.getLong("intro_" + DiscSession.label, 0) <= 0) learnIntroUntil = System.currentTimeMillis() + 20_000
        playBtn.requestFocus()
    }

    private fun updateNextEpisode() {
        if (!::player.isInitialized || menuMode || title.episode <= 0 || nextShown || nextCancelled || !AppPrefs.autoNext(this)) return
        val next = nextTitle() ?: return
        val len = lengthMs()
        if (len <= 0 || !player.isPlaying || len - currentMs() > 40_000) return
        nextShown = true
        skipBtn.visibility = View.GONE
        nextCardTitle.text = next.displayName
        nextCard.visibility = View.VISIBLE
        nextCard.alpha = 0f
        nextCard.animate().alpha(1f).setDuration(300).start()
        nextPlayNow.requestFocus()
        countdown = 10
        handler.post(countdownTick)
    }

    private fun cancelNextEpisode() {
        nextCancelled = true
        handler.removeCallbacks(countdownTick)
        nextCard.visibility = View.GONE
        playBtn.requestFocus()
    }

    private fun sleepNow() {
        DiscSession.sleepAt = 0
        if (!menuMode && !ended) Resume.save(this, title, currentMs(), lengthMs())
        ended = true
        if (::player.isInitialized) player.pause()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Toast.makeText(this, L.s("مؤقت النوم: تم إيقاف التشغيل 🌙", "Sleep timer: playback stopped 🌙"), Toast.LENGTH_LONG).show()
        handler.postDelayed({ finish() }, 1500)
    }

    // -------------------------------------------------------- DVD menus

    private fun inDiscMenu(): Boolean =
        dvdNav && runCatching { player.titles?.getOrNull(player.title)?.isMenu == true }.getOrDefault(false)

    private fun goToDiscMenu() {
        val ts = runCatching { player.titles }.getOrNull() ?: return
        val i = ts.indexOfFirst { it.isMenu }
        if (i >= 0) { player.title = i; overlay.visibility = View.GONE }
        else Toast.makeText(this, L.s("القرص ما فيه قائمة", "This disc has no menu"), Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------- overlay

    private fun showOverlay(focusPlay: Boolean) {
        handler.removeCallbacks(hideOverlay)
        overlay.animate().cancel()
        overlay.alpha = 1f
        overlay.visibility = View.VISIBLE
        updateProgress()
        if (focusPlay) playBtn.requestFocus()
        scheduleHide()
    }

    private fun scheduleHide() {
        handler.removeCallbacks(hideOverlay)
        handler.postDelayed(hideOverlay, 5000)
    }

    private fun updateLoading() {
        // The loading text sits in the middle of the screen: hide the big buttons meanwhile so they don't overlap.
        if (::centreRow.isInitialized) centreRow.visibility = if (loading.visibility == View.VISIBLE) View.INVISIBLE else View.VISIBLE
        if (loading.visibility != View.VISIBLE) return
        val secs = (System.currentTimeMillis() - startedAt) / 1000
        loadingStats.text = L.s("مقروء: %.1f MB  ·  أخطاء قراءة: %d  ·  آخر قراءة: %d ms  ·  %d ث", "Read: %.1f MB  ·  Read errors: %d  ·  Last read: %d ms  ·  %d s").f(
            DLog.bytesServed / 1048576.0, DLog.readErrors, DLog.lastReadMs, secs)
        loadingLog.text = DLog.tail(8).joinToString("\n")
    }

    private fun lengthMs(): Long = player.length.takeIf { it > 0 } ?: if (menuMode) 0 else title.durationMs

    private fun currentMs(): Long {
        val t = player.time
        return if (player.length > 0 || t > 0) t else (player.position * title.durationMs).toLong()
    }

    private fun updateProgress() {
        if (!::player.isInitialized) return
        val len = lengthMs()
        val now = currentMs()
        seek.progress = if (len > 0) (now * 1000 / len).toInt().coerceIn(0, 1000) else (player.position * 1000).toInt()
        timeNow.text = Ui.formatTime(now)
        timeLeft.text = if (len > 0) "-" + Ui.formatTime(maxOf(0, len - now)) else ""
    }

    private fun seekTo(ms: Long) {
        if (player.length > 0) player.setTime(ms.coerceIn(0, player.length - 1000))
        else if (title.durationMs > 0) player.position = (ms.toFloat() / title.durationMs).coerceIn(0f, 0.999f)
    }

    private fun seekBy(deltaMs: Long) {
        val len = player.length
        if (len > 0) {
            player.setTime((player.time + deltaMs).coerceIn(0, len - 1000))
        } else if (title.durationMs > 0) {
            player.position = (player.position + deltaMs.toFloat() / title.durationMs).coerceIn(0f, 0.999f)
        }
        if (System.currentTimeMillis() < learnIntroUntil) {
            handler.postDelayed({ prefs.edit().putLong("intro_" + DiscSession.label, currentMs()).apply() }, 400)
        }
        if (overlay.visibility != View.VISIBLE) showOverlay(false)
        updateProgress()
        scheduleHide()
    }

    private fun togglePause() {
        if (player.isPlaying) player.pause() else player.play()
        showOverlay(false)
    }

    private fun nextTitle(): DiscTitle? {
        if (menuMode) return null
        if (title.audioCd) return DiscSession.titles.firstOrNull { it.audioCd && it.id == title.id + 1 }
        if (title.episode <= 0) return null
        return DiscSession.titles.firstOrNull { it.episode == title.episode + 1 }
    }

    private fun openTitle(t: DiscTitle) {
        if (!ended) Resume.save(this, title, currentMs(), lengthMs())
        ended = true
        handler.removeCallbacks(countdownTick)
        startActivity(Intent(this, PlayerActivity::class.java).putExtra(EXTRA_VTS, t.id)
            .putExtra("subtitle_language", intent.getStringExtra("subtitle_language")))
        finish()
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (!::player.isInitialized) return super.dispatchKeyEvent(e)
        if (::saver.isInitialized && saver.visibility == View.VISIBLE) {
            if (e.action == KeyEvent.ACTION_UP) { stopSaver(); if (saverDelay > 0) handler.postDelayed(showSaver, saverDelay); showOverlay(true) }
            return true
        }
        if (e.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(e)
        if (!player.isPlaying) { handler.removeCallbacks(showSaver); if (saverDelay > 0) handler.postDelayed(showSaver, saverDelay) }
        when (e.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { togglePause(); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { player.play(); showOverlay(false); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { player.pause(); return true }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { seekBy(-60_000); return true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seekBy(60_000); return true }
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (filePath != null) nextFile()?.let { openFile(it) } ?: stepChapter(1)
                else nextTitle()?.let { openTitle(it) } ?: stepChapter(1)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { stepChapter(-1); return true }
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD -> { stepChapter(1); return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> { stepChapter(-1); return true }
            KeyEvent.KEYCODE_MEDIA_STOP -> { finish(); return true }
        }
        if (panel.visibility == View.VISIBLE) {
            if (e.keyCode == KeyEvent.KEYCODE_BACK) { closePanel(); return true }
            return super.dispatchKeyEvent(e)
        }
        if (nextCard.visibility == View.VISIBLE) {
            if (e.keyCode == KeyEvent.KEYCODE_BACK) { cancelNextEpisode(); return true }
            return super.dispatchKeyEvent(e)
        }
        val overlayShown = overlay.visibility == View.VISIBLE && overlay.alpha > 0.5f
        // Real DVD menu on screen: the remote moves between the menu buttons.
        if (!overlayShown && inDiscMenu()) {
            when (e.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> { player.navigate(MediaPlayer.Navigate.Up); return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { player.navigate(MediaPlayer.Navigate.Down); return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { player.navigate(MediaPlayer.Navigate.Left); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { player.navigate(MediaPlayer.Navigate.Right); return true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    player.navigate(MediaPlayer.Navigate.Activate); return true
                }
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> { showOverlay(true); return true }
            }
            return super.dispatchKeyEvent(e)
        }
        if (overlayShown) {
            if (e.keyCode == KeyEvent.KEYCODE_BACK) {
                handler.removeCallbacks(hideOverlay)
                overlay.visibility = View.GONE
                return true
            }
            scheduleHide()
            return super.dispatchKeyEvent(e)
        }
        if (skipBtn.visibility == View.VISIBLE &&
            e.keyCode in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            skipIntro(); return true
        }
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE -> {
                togglePause(); playBtn.requestFocus(); return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> { seekBy(-AppPrefs.seekStep(this) * 1000L); seek.requestFocus(); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { seekBy(AppPrefs.seekStep(this) * 1000L); seek.requestFocus(); return true }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_INFO -> { showOverlay(true); return true }
            KeyEvent.KEYCODE_MENU -> { showOverlay(false); openPanel("audio"); return true }
        }
        return super.dispatchKeyEvent(e)
    }

    // ------------------------------------------------------- audio / subs

    private fun audioChoices(): List<Pair<Int, String>> {
        val tracks = player.audioTracks?.filter { it.id >= 0 } ?: return emptyList()
        val names = if (!menuMode && title.audio.size == tracks.size) title.audio else tracks.map { it.name }
        return tracks.mapIndexed { i, tr -> tr.id to names[i] }
    }

    private fun subChoices(): List<Pair<Int, String>> {
        val tracks = player.spuTracks?.filter { it.id >= 0 } ?: emptyList()
        val names = if (!menuMode && title.subs.size == tracks.size) title.subs else tracks.map { it.name }
        return listOf(-1 to L.s("بدون ترجمة", "No subtitles")) + tracks.mapIndexed { i, tr -> tr.id to names[i] }
    }

    private fun autoSelectArabic() {
        if (isFinishing || menuMode) return
        val wanted = intent.getStringExtra("subtitle_language") ?: AppPrefs.defaultSubs(this)
        DLog.add("auto subs: externalSubs=$externalSubs tracks=${subChoices().drop(1).map { it.second }}")
        if (!externalSubs) {
            if (wanted == "إيقاف") player.setSpuTrack(-1)
            else {
                val found = subChoices().drop(1).firstOrNull { langMatches(it.second, wanted) }
                found?.let { player.setSpuTrack(it.first) }
                // No Arabic in the film: use (or make) an Arabic translation of the English file next to it.
                DLog.add("auto subs: wanted=$wanted found=${found?.second} file=${filePath != null}")
                if (found == null && wanted == "العربية" && filePath != null) {
                    val sources = SubTranslate.sidecars(java.io.File(filePath!!))
                    DLog.add("auto subs: text files next to the film: ${sources.map { it.name }}")
                    if (sources.none { SubTranslate.looksArabic(it) }) sources.firstOrNull()?.let { src ->
                        val done = SubTranslate.cached(this, src)
                        if (done != null) loadSubFile(done, false)
                        else if (prefs.getBoolean("auto_tr", true)) translateAndLoad(src, quiet = true)
                    }
                }
            }
        }
        if (AppPrefs.defaultAudio(this) == "العربية")
            audioChoices().firstOrNull { langMatches(it.second, "العربية") }?.let { player.setAudioTrack(it.first) }
    }

    private fun loadSubFile(f: java.io.File, announce: Boolean) {
        externalSubs = player.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(f), true)
        subFile = f
        DLog.add("arabic subtitle loaded: ${f.name} ($externalSubs)")
        if (announce) Toast.makeText(this, if (externalSubs) L.s("الترجمة العربية جاهزة ✓", "Arabic subtitles ready ✓") else L.s("تعذّر تشغيل ملف الترجمة", "Couldn't load the subtitle file"), Toast.LENGTH_LONG).show()
        if (panel.visibility == View.VISIBLE) renderPanel(false)
    }

    private fun videoFile(): java.io.File? = filePath?.let { java.io.File(it) }?.takeIf { it.isFile }

    /** The subtitle file to re-time: the one loaded, else a text file next to the film. */
    private fun syncSource(): java.io.File? =
        subFile?.takeIf { it.isFile } ?: videoFile()?.let { SubTranslate.sidecars(it).firstOrNull() }

    /** Loads a re-timed copy and clears the manual delay (the new file already has the right times). */
    private fun applyRetimed(f: java.io.File, msg: String) {
        prefs.edit().putLong("sdelay", 0).apply()
        player.setSpuDelay(0)
        OnlineSubs.remember(this, title, f)
        externalSubs = player.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(f), true)
        subFile = f
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        if (panel.visibility == View.VISIBLE) renderPanel(false)
    }

    /** Listens to the film's sound and lines the subtitles up with the speech (offset and frame-rate drift). */
    private fun autoSync(src: java.io.File) {
        val video = videoFile() ?: return
        val cues = SubSync.read(src)
        if (cues.size < 10) { Toast.makeText(this, L.s("ملف الترجمة قصير أو غير مقروء", "The subtitle file is too short or unreadable"), Toast.LENGTH_LONG).show(); return }
        var cancelled = false
        val dlg = AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle(L.s("جاري مزامنة الترجمة مع الصوت…", "Syncing subtitles with the sound…"))
            .setMessage(L.s("يسمع بداية الفيلم ووسطه ونهايته. ممكن ياخذ دقيقة.", "Listening to the start, middle and end of the film. This can take a minute."))
            .setNegativeButton(L.s("إلغاء", "Cancel")) { _, _ -> cancelled = true }
            .setCancelable(false).show()
        val len = lengthMs()
        kotlin.concurrent.thread(name = "SubSync") {
            val fit = runCatching {
                SubSync.autoAlign(video, cues, len, { p -> runOnUiThread { dlg.setMessage("$p%") } }, { cancelled || isFinishing })
            }.onFailure { DLog.add("subsync failed: $it") }.getOrNull()
            runOnUiThread {
                if (dlg.isShowing) dlg.dismiss()
                if (cancelled || isFinishing) return@runOnUiThread
                if (fit == null) {
                    AlertDialog.Builder(this, R.style.DialogTheme)
                        .setTitle(L.s("ما قدرت أضبطها تلقائياً", "Couldn't sync automatically"))
                        .setMessage(L.s("صوت الفيلم ما انقرأ أو الكلام ما كان واضح. جرّب المزامنة السريعة.", "The sound couldn't be read or the speech wasn't clear. Try quick sync."))
                        .setPositiveButton(L.s("مزامنة سريعة", "Quick sync")) { _, _ -> quickSync(src) }
                        .setNegativeButton(L.s("إغلاق", "Close"), null).show()
                    return@runOnUiThread
                }
                val f = SubSync.retimed(this, cues, fit.scale, fit.offsetMs, src.name)
                val drift = if (fit.scale != 1.0) L.s(" + تصحيح سرعة الإطارات", " + frame-rate fix") else ""
                applyRetimed(f, L.s("تم ضبط التوقيت ✓ (%+.1f ثانية%s)", "Timing fixed ✓ (%+.1f s%s)").f(fit.offsetMs / 1000.0, drift))
            }
        }
    }

    /** Pick a line you are about to hear, then press OK the moment it's spoken: every line moves by the same amount. */
    private fun quickSync(src: java.io.File) {
        val cues = SubSync.read(src)
        if (cues.isEmpty()) { Toast.makeText(this, L.s("ملف الترجمة غير مقروء", "The subtitle file can't be read"), Toast.LENGTH_LONG).show(); return }
        closePanel()
        val now = currentMs()
        val delay = prefs.getLong("sdelay", 0)
        // Lines around what should be on screen now, from a little before to a minute and a half after.
        val subNow = now - delay
        val around = cues.filter { it.start in (subNow - 20_000)..(subNow + 90_000) }.take(12)
            .ifEmpty { cues.filter { it.start >= subNow }.take(12) }.ifEmpty { cues.takeLast(12) }
        player.pause()
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle(L.s("اختر جملة بتسمعها بعد شوي", "Pick a line you'll hear soon"))
            .setItems(around.map { it.text.replace('\n', ' ').take(70) }.toTypedArray()) { _, i ->
                val cue = around[i]
                player.play()
                AlertDialog.Builder(this, R.style.DialogTheme)
                    .setTitle(L.s("اضغط OK أول ما تنقال:", "Press OK the moment you hear:"))
                    .setMessage("«${cue.text}»\n\n" + L.s("إذا فاتتك، ارجع للوراء وجرّب مرة ثانية.", "If you missed it, rewind and try again."))
                    .setPositiveButton(L.s("الحين ✓", "Now ✓")) { _, _ ->
                        // A little for the time it takes to press the button.
                        val shift = currentMs() - 300 - cue.start
                        val f = SubSync.retimed(this, cues, 1.0, shift, src.name)
                        applyRetimed(f, L.s("تم ضبط التوقيت ✓ (%+.1f ثانية)", "Timing fixed ✓ (%+.1f s)").f(shift / 1000.0))
                    }
                    .setNegativeButton(L.s("إلغاء", "Cancel"), null)
                    .show()
            }
            .setNegativeButton(L.s("إلغاء", "Cancel")) { _, _ -> player.play() }
            .show()
    }

    /** "Translate to Arabic": English file next to the film, else the downloaded one, else download English first. */
    private fun autoTranslate() {
        val sources = ArrayList<java.io.File>()
        filePath?.let { sources += SubTranslate.sidecars(java.io.File(it)) }
        OnlineSubs.saved(this, title)?.let { sources += it }
        val src = sources.firstOrNull { !SubTranslate.looksArabic(it) }
        when {
            src != null -> translateAndLoad(src, quiet = false)
            sources.isNotEmpty() -> loadSubFile(sources.first(), true)
            else -> OnlineSubs.pick(this, searchName(), "en", title, video = videoFile()) { f -> translateAndLoad(f, quiet = false) }
        }
    }

    private fun translateAndLoad(src: java.io.File, quiet: Boolean) {
        var cancelled = false
        val dlg = if (quiet) null else AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle(L.s("جاري الترجمة إلى العربي…", "Translating to Arabic…"))
            .setMessage("0%")
            .setNegativeButton(L.s("إلغاء", "Cancel")) { _, _ -> cancelled = true }
            .setCancelable(false).show()
        if (quiet) Toast.makeText(this, L.s("ما فيه ترجمة عربية، جاري ترجمة الإنجليزية…", "No Arabic subtitles, translating the English ones…"), Toast.LENGTH_LONG).show()
        kotlin.concurrent.thread(name = "SubTranslate") {
            val r = runCatching {
                SubTranslate.toArabic(this, src, { d, t -> runOnUiThread { dlg?.setMessage("${d * 100 / t.coerceAtLeast(1)}%   ($d / $t)") } }, { cancelled || isFinishing })
            }
            runOnUiThread {
                dlg?.let { if (it.isShowing) it.dismiss() }
                if (cancelled || isFinishing) return@runOnUiThread
                val f = r.getOrNull()
                if (f == null) {
                    DLog.add("translate failed: ${r.exceptionOrNull()}")
                    Toast.makeText(this, L.s("تعذّرت الترجمة. تأكد من الإنترنت وجرّب مرة ثانية", "Couldn't translate. Check the internet and try again"), Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                OnlineSubs.remember(this, title, f)
                loadSubFile(f, true)
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) Ui.fullscreen(window)
    }

    override fun onStop() {
        super.onStop()
        if (::player.isInitialized && !menuMode) {
            val len = lengthMs()
            val now = currentMs()
            if (!ended && loading.visibility != View.VISIBLE) Resume.save(this, title, now, len)
            if (demoUrl == null && filePath == null && len > 0 && (title.isMain || title.episode > 0 || title.audioCd))
                Library.update(this, DiscSession.label, progress = if (ended) 1f else (now.toFloat() / len).coerceIn(0f, 1f))
        }
        if (::player.isInitialized && player.isPlaying) player.pause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (::player.isInitialized) {
            player.setEventListener(null)
            player.stop()
            player.detachViews()
            player.release()
            libVlc.release()
        }
        if (menuMode) DiscImage.close()
        super.onDestroy()
    }
}
