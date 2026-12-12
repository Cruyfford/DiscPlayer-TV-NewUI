package com.cruyfford.discplayer

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

class MainActivity : Activity() {

    companion object {
        private const val ACTION_PERMISSION = "com.cruyfford.discplayer.newui.USB_PERMISSION"
        private const val TAG = "DiscPlayer"
    }

    private lateinit var usb: UsbManager
    private val worker = Executors.newSingleThreadExecutor()
    private val net = Executors.newSingleThreadExecutor()
    @Volatile private var destroyed = false
    @Volatile private var generation = 0
    private var lookupGen = 0
    private val pending = ArrayDeque<UsbDevice>()

    private lateinit var bgImage: ImageView
    private lateinit var clock: TextView
    private var posterBmp: Bitmap? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val clockTick = object : Runnable {
        override fun run() {
            clock.text = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date())
            handler.postDelayed(this, 15_000)
        }
    }
    private lateinit var driveChip: TextView
    private lateinit var regionChip: TextView

    private lateinit var statusPanel: LinearLayout
    private lateinit var statusIcon: TextView
    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var statusEject: TextView

    private lateinit var heroPanel: LinearLayout
    private lateinit var poster: ImageView
    private lateinit var posterHolder: TextView
    private lateinit var discBadge: TextView
    private lateinit var movieTitle: TextView
    private lateinit var arTitle: TextView
    private lateinit var metaRow: LinearLayout
    private lateinit var plot: TextView
    private lateinit var warning: TextView
    private lateinit var playButton: TextView
    private lateinit var continueButton: TextView
    private lateinit var discTypeChip: TextView
    private lateinit var subtitleRow: LinearLayout
    private var subtitleLanguage = ""
    private var uiScale = 1f
    private var currentTitleName = ""
    private lateinit var regionButton: TextView
    private lateinit var extrasHeader: TextView
    private lateinit var extrasRow: LinearLayout
    private lateinit var menuButton: TextView
    private lateinit var canvas: FrameLayout
    private lateinit var libraryHeader: TextView
    private lateinit var libraryScroll: HorizontalScrollView
    private lateinit var libraryRow: LinearLayout
    private lateinit var saver: FrameLayout
    private lateinit var saverImage: ImageView
    private lateinit var saverTitle: TextView
    private lateinit var saverClock: TextView
    private var resumed = false
    private val idleSaver = Runnable { if (resumed && !isFinishing) startSaver() }
    private var currentPosterUrl = ""

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device: UsbDevice? = if (Build.VERSION.SDK_INT >= 33)
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            when (intent.action) {
                ACTION_PERMISSION -> {
                    if (device != null && intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) probe(device)
                    else nextDevice()
                }
                // Give Android a moment to mount a USB stick first, so it is never mistaken for a drive.
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> if (DiscSession.scsi == null) handler.postDelayed({ if (DiscSession.scsi == null && !destroyed) connect() }, 3000)
                UsbManager.ACTION_USB_DEVICE_DETACHED -> if (DiscSession.scsi != null && device != null) {
                    if (usb.deviceList.values.none { UsbScsi.hasMassStorage(it) }) {
                        generation++
                        worker.execute { DiscSession.reset() }
                        showNoDrive()
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usb = getSystemService(Context.USB_SERVICE) as UsbManager
        Ui.fullscreen(window)
        buildUi()
        val filter = IntentFilter().apply {
            addAction(ACTION_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        if (intent.getStringExtra("play_url") == null) Snap.schedule(this)
        if (intent.getBooleanExtra("demo", false)) { loadDemo(); return }
        if (DiscSession.ready) showTitles() else connect()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) Ui.fullscreen(window)
    }

    private var langVersion = L.version

    override fun onResume() {
        super.onResume()
        if (langVersion != L.version) { langVersion = L.version; recreate(); return }
        resumed = true
        clockTick.run()
        if (heroPanel.visibility == View.VISIBLE) refreshCards() else refreshLibrary()
        poke()
    }

    override fun onPause() {
        resumed = false
        handler.removeCallbacks(clockTick)
        handler.removeCallbacks(idleSaver)
        stopSaver()
        super.onPause()
    }

    // ------------------------------------------------------------ screensaver

    /** Any remote key: restart the idle timer; hides the screensaver if it is showing. */
    private fun poke() {
        handler.removeCallbacks(idleSaver)
        val m = AppPrefs.saverMinutes(this)
        if (m > 0) handler.postDelayed(idleSaver, m * 60_000L)
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (::saver.isInitialized && saver.visibility == View.VISIBLE) {
            if (event.action == android.view.KeyEvent.ACTION_UP) { stopSaver(); poke() }
            return true
        }
        poke()
        return super.dispatchKeyEvent(event)
    }

    private fun saverPictures(): List<Bitmap> {
        val list = ArrayList<Bitmap>()
        (DiscSession.backdrop ?: posterBmp)?.let { list += it }
        if (list.isEmpty()) Library.list(this).take(8).forEach { e ->
            runCatching { MovieLookup.cachedPoster(this, e.posterUrl) }.getOrNull()?.let { list += it }
        }
        return list
    }

    private var saverIndex = 0

    private fun startSaver() {
        val pics = saverPictures()
        saverTitle.text = when {
            heroPanel.visibility == View.VISIBLE -> arTitle.text
            else -> "DiscPlayer-TV"
        }
        saverClock.text = clock.text
        saver.alpha = 0f
        saver.visibility = View.VISIBLE
        saver.animate().alpha(1f).setDuration(1500).start()
        saverIndex = 0
        saverImage.setImageBitmap(pics.firstOrNull())
        if (pics.isEmpty()) saverImage.setImageResource(R.drawable.banner)
        saverImage.scaleType = if (pics.isEmpty()) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
        drift(true, pics)
    }

    private fun drift(out: Boolean, pics: List<Bitmap>) {
        if (saver.visibility != View.VISIBLE) return
        saverClock.text = clock.text
        saverImage.animate().scaleX(if (out) 1.18f else 1.03f).scaleY(if (out) 1.18f else 1.03f)
            .translationX(if (out) -dp(50).toFloat() else dp(40).toFloat()).translationY(if (out) dp(10).toFloat() else -dp(10).toFloat())
            .setDuration(22_000).withEndAction {
                if (pics.size > 1 && !out) {
                    saverIndex = (saverIndex + 1) % pics.size
                    saverImage.animate().alpha(0f).setDuration(800).withEndAction {
                        saverImage.setImageBitmap(pics[saverIndex])
                        saverImage.animate().alpha(0.9f).setDuration(800).start()
                        drift(!out, pics)
                    }.start()
                } else drift(!out, pics)
            }.start()
    }

    private fun stopSaver() {
        if (!::saver.isInitialized || saver.visibility != View.VISIBLE) return
        saverImage.animate().cancel()
        saver.visibility = View.GONE
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (DiscSession.scsi == null) connect()
    }

    override fun onDestroy() {
        destroyed = true
        generation++
        runCatching { unregisterReceiver(receiver) }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ UI

    private fun dp(v: Int) = Ui.dp(this, v)

    /** kind: 0 = main (white), 1 = glass, 2 = accent */
    private fun pill(label: String, kind: Int, onClick: () -> Unit): TextView = TextView(this).apply {
        text = Ui.clean(label)
        textSize = 18f
        typeface = Ui.font(context, true)
        gravity = Gravity.CENTER
        setPadding(dp(28), dp(11), dp(28), dp(11))
        setTextColor(if (kind == 1) Ui.TEXT else Ui.ON_ACCENT)
        val normal = if (kind == 1) Ui.GLASS else Ui.ACCENT
        val focused = if (kind == 1) Ui.GLASS_FOCUS else Ui.ACCENT_BRIGHT
        Ui.focusStyle(this, normal, focused, 14)
        setOnClickListener { onClick() }
    }

    private fun chip(label: String, color: Int = Ui.GLASS, textColor: Int = Ui.TEXT) = TextView(this).apply {
        text = label
        textSize = 14f
        setTextColor(textColor)
        typeface = Ui.font(context, true)
        setPadding(dp(14), dp(6), dp(14), dp(6))
        background = Ui.rounded(this@MainActivity, color, 20)
    }

    // The reference design uses a 1536x864 canvas; scale every element together
    // so the composition stays consistent on 1080p and 4K televisions.
    private fun px(n: Int) = (n * uiScale).toInt().coerceAtLeast(if (n > 0) 1 else 0)
    private fun sized(v: TextView, size: Int) = v.apply {
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px(size).toFloat())
        includeFontPadding = false
    }
    /**
     * Places [v] on the 1536x864 design canvas. Containers whose tag holds their design width are
     * mirrored in English, so the Arabic right-to-left composition becomes left-to-right.
     */
    private fun put(parent: FrameLayout, v: View, x: Int, y: Int, w: Int, h: Int, mirror: Boolean = true, shift: Boolean = false) {
        val pw = parent.tag as? Int
        val mx = when {
            !L.en || !mirror || pw == null -> x
            // Left-aligned text of the details column: keep it left-aligned, just move the column.
            shift -> x - 368
            else -> pw - x - w
        }
        parent.addView(v, FrameLayout.LayoutParams(px(w), px(h), Gravity.TOP or Gravity.LEFT).apply {
            leftMargin = px(mx); topMargin = px(y)
        })
    }
    private fun glass(v: View, primary: Boolean = false) {
        fun surface(focused: Boolean) = GradientDrawable().apply {
            setColor(when {
                primary -> if (focused) Ui.ACCENT_BRIGHT else Ui.ACCENT
                focused -> Ui.CARD_FOCUS
                else -> 0xD9151922.toInt()
            })
            cornerRadius = px(14).toFloat()
            if (focused) setStroke(px(3), if (primary) Ui.TEXT else Ui.ACCENT) else setStroke(px(1), Ui.LINE)
        }
        if (v is TextView) v.setTextColor(if (primary) Ui.ON_ACCENT else Ui.TEXT)
        v.background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), surface(true))
            addState(intArrayOf(android.R.attr.state_pressed), surface(true))
            addState(intArrayOf(), surface(false))
        }
        v.isFocusable = true; v.isClickable = true
        v.setOnFocusChangeListener { view, has ->
            view.animate().scaleX(if (has) 1.05f else 1f).scaleY(if (has) 1.05f else 1f).setDuration(130).start()
            view.elevation = if (has) px(12).toFloat() else 0f
        }
    }
    private fun action(label: String, size: Int = 23, primary: Boolean = false, click: () -> Unit) =
        sized(Ui.text(this, Ui.clean(label), 18f, Ui.TEXT, true), size).apply {
            gravity = Gravity.CENTER; maxLines = 1
            glass(this, primary); setOnClickListener { click() }
        }

    private fun buildUi() {
        val c = this
        val dm = resources.displayMetrics
        uiScale = minOf(dm.widthPixels / 1536f, dm.heightPixels / 864f)
        val root = FrameLayout(c).apply {
            setBackgroundColor(0xFF0B0D12.toInt()); layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        canvas = FrameLayout(c).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR; clipChildren = false }
        root.addView(canvas, FrameLayout.LayoutParams(px(1536), px(864), Gravity.CENTER))
        bgImage = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; alpha = 0f }
        put(canvas, bgImage, if (L.en) 0 else 440, 0, 1096, 680)
        put(canvas, View(c).apply {
            background = GradientDrawable(if (L.en) GradientDrawable.Orientation.RIGHT_LEFT else GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0xFF0B0D12.toInt(), 0xA00B0D12.toInt(), 0x330B0D12))
        }, 0, 0, 1536, 680)
        put(canvas, View(c).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xFF0B0D12.toInt(), 0xD00B0D12.toInt(), 0x000B0D12))
        }, 0, 360, 1536, 504)
        // Status panel (no drive / no disc / working)
        statusPanel = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        statusIcon = Ui.text(c, "🔌", 76f).apply { gravity = Gravity.CENTER }
        statusTitle = Ui.text(c, "", 32f, bold = true).apply { gravity = Gravity.CENTER }
        statusDetail = Ui.text(c, "", 18f, Ui.SUB).apply { gravity = Gravity.CENTER; maxWidth = dp(760) }
        spinner = ProgressBar(c).apply { isIndeterminate = true; visibility = View.GONE }
        statusPanel.addView(statusIcon)
        statusPanel.addView(statusTitle, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        statusPanel.addView(statusDetail, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        statusPanel.addView(spinner, LinearLayout.LayoutParams(dp(44), dp(44)).apply { topMargin = dp(20) })
        val sb = Ui.row(c).apply { gravity = Gravity.CENTER }
        sb.clipChildren = false; sb.clipToPadding = false; sb.setPadding(dp(12), dp(10), dp(12), dp(10))
        statusPanel.clipChildren = false; statusPanel.clipToPadding = false
        sb.addView(pill(L.s("📁  مكتبة الفلاشة", "📁  USB library"), 0) { startActivity(Intent(this, UsbLibraryActivity::class.java)) })
        sb.addView(pill(L.s("↻  إعادة الفحص", "↻  Rescan"), 1) { rescan() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(16) })
        sb.addView(pill(L.s("⚙  الإعدادات", "⚙  Settings"), 1) { startActivity(Intent(this, SettingsActivity::class.java)) }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(16) })
        statusEject = pill(L.s("⏏  إخراج القرص", "⏏  Eject disc"), 1) { eject() }
        sb.addView(statusEject, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(16) })
        statusPanel.addView(sb, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(28) })
        canvas.addView(statusPanel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { topMargin = px(90) })


        heroPanel = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE; clipChildren = false }
        val hero = FrameLayout(c).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR; clipChildren = false; tag = 1536 }
        heroPanel.addView(hero, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        canvas.addView(heroPanel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val posterFrame = FrameLayout(c).apply {
            background = Ui.rounded(c, Ui.CARD, 14)
            outlineProvider = ViewOutlineProvider.BACKGROUND; clipToOutline = true
        }
        posterHolder = sized(Ui.text(c, "💿", 80f), 80).apply { gravity = Gravity.CENTER }
        posterFrame.addView(posterHolder, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        poster = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; alpha = 0f }
        posterFrame.addView(poster, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        posterFrame.addView(View(c).apply {
            background = GradientDrawable().apply { setColor(0x00000000); cornerRadius = px(14).toFloat(); setStroke(px(1), Ui.LINE) }
        }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        put(hero, posterFrame, 76, 104, 326, 480)

        arTitle = sized(Ui.text(c, "", 36f, Ui.TEXT, true), 60).apply { gravity = Gravity.LEFT or Gravity.CENTER_VERTICAL; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        movieTitle = sized(Ui.text(c, "", 25f, Ui.TEXT_SOFT, true), 35).apply {
            gravity = Gravity.LEFT or Gravity.CENTER_VERTICAL; textDirection = View.TEXT_DIRECTION_FIRST_STRONG; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        put(hero, arTitle, 446, 92, 1000, 78, shift = true)
        put(hero, movieTitle, 446, 170, 1000, 45, shift = true)
        metaRow = Ui.row(c).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR }
        put(hero, metaRow, 448, 225, 990, 42, shift = true)
        discBadge = sized(Ui.text(c, "", 16f, Ui.ON_ACCENT, true), 22).apply {
            gravity = Gravity.CENTER; maxLines = 1
            background = GradientDrawable().apply { setColor(Ui.ACCENT); cornerRadius = px(10).toFloat() }
        }
        put(hero, discBadge, 448, 285, 420, 41, shift = true)
        plot = sized(Ui.text(c, "", 16f, 0xFFD5D9E2.toInt()), 23).apply {
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; gravity = L.startG or Gravity.CENTER_VERTICAL
        }
        put(hero, plot, 448, 339, if (L.en) 1000 else 900, 66, shift = true)
        warning = sized(Ui.text(c, "", 16f, Ui.GOLD, true), 17).apply { maxLines = 1; visibility = View.GONE; gravity = L.startG }
        put(hero, warning, 448, 409, 1019, 24, shift = true)

        val settings = action(L.s("الإعدادات  ⚙", "⚙  Settings")) { showPremiumSettings() }
        val online = action(L.s("الترجمة من الإنترنت  ⇩", "⇩  Online subtitles")) { searchOnlineSubtitles() }
        continueButton = action(L.s("متابعة  ◉", "◉  Resume")) { mainTitle()?.let { play(it) } }
        playButton = action(L.s("تشغيل  ▶", "▶  Play"), 27, true) { mainTitle()?.let { play(it, !AppPrefs.autoResume(this)) } }
        regionButton = action(L.s("ضبط المنطقة", "Set region")) { askRegion() }.apply { visibility = View.GONE }
        put(hero, settings, 436, 435, 223, 62)
        put(hero, online, 674, 435, 312, 62)
        put(hero, continueButton, 1001, 435, 213, 62)
        put(hero, playButton, 1229, 435, 239, 62)
        put(hero, regionButton, 1115, 283, 353, 43, shift = true)
        menuButton = action(L.s("قائمة القرص  ☰", "☰  Disc menu"), 20) { playDiscMenu() }.apply { visibility = View.GONE }
        put(hero, menuButton, 884, 283, 216, 43, shift = true)

        val subtitleBar = FrameLayout(c).apply {
            background = GradientDrawable().apply { setColor(0xCC151922.toInt()); cornerRadius = px(16).toFloat(); setStroke(px(1), Ui.LINE) }
            tag = 1032
        }
        put(hero, subtitleBar, 436, 524, 1032, 62)
        val scroll = HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; layoutDirection = View.LAYOUT_DIRECTION_LTR; clipChildren = false; clipToPadding = false }
        subtitleRow = Ui.row(c).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR; setPadding(px(8), px(6), px(8), px(6)); clipChildren = false }
        scroll.addView(subtitleRow, FrameLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT))
        put(subtitleBar, scroll, 10, 3, 850, 56)
        put(subtitleBar, sized(Ui.text(c, L.s("الترجمة:  CC", "CC  Subtitles:"), 15f, Ui.SUB, true), 21).apply { gravity = Gravity.CENTER }, 858, 0, 172, 62)

        extrasHeader = sized(Ui.text(c, L.s("عناوين أخرى في القرص  ▤", "▤  More titles on this disc"), 17f, Ui.TEXT, true), 26).apply { gravity = L.startG or Gravity.CENTER_VERTICAL }
        put(hero, extrasHeader, 78, 615, 1390, 48)
        val hs = HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; clipToPadding = false; clipChildren = false; layoutDirection = View.LAYOUT_DIRECTION_LTR }
        extrasRow = Ui.row(c).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR; setPadding(px(5), px(8), px(5), px(8)); clipChildren = false }
        hs.addView(extrasRow, FrameLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT))
        put(hero, hs, 76, 671, 1380, 164)
        put(hero, action("‹", 30) { hs.smoothScrollBy(-px(550), 0) }, 28, 726, 44, 44, mirror = false)
        put(hero, action("›", 30) { hs.smoothScrollBy(px(550), 0) }, 1466, 726, 44, 44, mirror = false)

        val header = FrameLayout(c)
        put(canvas, header, 0, 0, 1536, 88)
        put(header, ImageView(c).apply { setImageResource(R.mipmap.ic_launcher) }, 48, 15, 63, 63)
        put(header, sized(Ui.text(c, "DiscPlayer-TV", 20f, Ui.TEXT, true), 30).apply { gravity = Gravity.LEFT; textDirection = View.TEXT_DIRECTION_LTR }, 130, 13, 280, 40)
        put(header, sized(Ui.text(c, L.s("مشغّل الأقراص", "Disc Player"), 16f, Ui.SUB), 22).apply { gravity = Gravity.LEFT }, 132, 49, 270, 29)
        discTypeChip = sized(Ui.text(c, "DiscPlayer", 15f, Ui.TEXT, true), 20).apply { gravity = Gravity.CENTER; background = Ui.rounded(c, Ui.GLASS, 22) }
        put(header, discTypeChip, 927, 20, 200, 42)
        driveChip = sized(Ui.text(c, L.s("لا يوجد قارئ", "No drive"), 15f, Ui.SUB, true), 20).apply { gravity = Gravity.CENTER; maxLines = 1; background = Ui.rounded(c, 0x2434C77B, 22) }
        put(header, driveChip, 1146, 20, 210, 42)
        clock = sized(Ui.text(c, "", 18f, Ui.TEXT, true), 24).apply { gravity = Gravity.CENTER }
        put(header, clock, 1375, 20, 130, 42)
        regionChip = sized(Ui.text(c, "", 12f), 15).apply { visibility = View.GONE; gravity = Gravity.CENTER }
        put(header, regionChip, 440, 26, 470, 30)

        // "شوهد مؤخراً": discs played before, shown while no disc is in the drive.
        libraryHeader = sized(Ui.text(c, L.s("شوهد مؤخراً  ⟲", "⟲  Recently watched"), 17f, Ui.TEXT, true), 26).apply { gravity = L.startG or Gravity.CENTER_VERTICAL; visibility = View.GONE }
        put(canvas, libraryHeader, 78, 610, 1390, 44)
        libraryScroll = HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; clipToPadding = false; clipChildren = false; layoutDirection = View.LAYOUT_DIRECTION_LTR; visibility = View.GONE }
        libraryRow = Ui.row(c).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR; setPadding(px(5), px(8), px(5), px(8)); clipChildren = false }
        libraryScroll.addView(libraryRow, FrameLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT))
        put(canvas, libraryScroll, 76, 656, 1390, 190)

        // Screensaver after 3 minutes without a key press.
        saver = FrameLayout(c).apply { setBackgroundColor(0xFF000000.toInt()); visibility = View.GONE; elevation = dp(40).toFloat() }
        saverImage = ImageView(c).apply { alpha = 0.9f }
        saver.addView(saverImage, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        saver.addView(View(c).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xE6000000.toInt(), 0x00000000))
        }, FrameLayout.LayoutParams(MATCH_PARENT, dp(320), Gravity.BOTTOM))
        val saverTexts = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(64), 0, dp(64), dp(48)) }
        saverClock = Ui.text(c, "", 54f, Ui.TEXT, true).apply { textDirection = View.TEXT_DIRECTION_LTR }
        saverTitle = Ui.text(c, "", 24f, Ui.TEXT_SOFT, true)
        saverTexts.addView(saverClock)
        saverTexts.addView(saverTitle)
        saver.addView(saverTexts, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        root.addView(saver, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root)
    }

    private fun showPremiumSettings() {
        val items = mutableListOf<Pair<String, () -> Unit>>()
        if (DiscSession.mediaKind == "DVD-Video" && DiscSession.titles.isNotEmpty()) items += L.s("📀  قائمة القرص الأصلية", "📀  Original disc menu") to { playDiscMenu() }
        if (DiscSession.titles.isNotEmpty() && DiscSession.scsi != null) items += L.s("💾  نسخ القرص إلى فلاشة / هارديسك", "💾  Copy the disc to USB / hard disk") to { askRip() }
        if (DiscSession.mediaKind != "Audio CD") items += L.s("✎  اسم الفيلم", "✎  Movie name") to { askName() }
        if (DiscSession.scsi != null) items += L.s("🌍  ضبط منطقة DVD", "🌍  Set DVD region") to { askRegion() }
        items += L.s("⏏  إخراج القرص", "⏏  Eject disc") to { eject() }
        items += L.s("↻  إعادة الفحص", "↻  Rescan") to { rescan() }
        items += L.s("🩺  تشخيص القارئ", "🩺  Drive diagnostics") to { startActivity(Intent(this, DiagActivity::class.java)) }
        items += L.s("📁  تشغيل من الفلاشة", "📁  Play from USB") to { startActivity(Intent(this, UsbLibraryActivity::class.java)) }
        items += L.s("📤  إرسال من الكمبيوتر للفلاشة", "📤  Send from computer to USB") to { startActivity(Intent(this, UploadActivity::class.java)) }
        items += L.s("⚙  إعدادات البرنامج", "⚙  App settings") to { startActivity(Intent(this, SettingsActivity::class.java)) }
        AlertDialog.Builder(this, R.style.DialogTheme).setTitle(L.s("القرص والإعدادات", "Disc & settings"))
            .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }.show()
    }

    // ------------------------------------------------------------ DVD menu / copy

    private fun playDiscMenu() {
        if (!DiscImage.supported) { Toast.makeText(this, L.s("قائمة القرص تحتاج أندرويد 8 أو أحدث", "Disc menus need Android 8 or newer"), Toast.LENGTH_LONG).show(); return }
        if (DiscSession.keyRanges.isEmpty()) { Toast.makeText(this, L.s("هذا القرص ما فيه قائمة DVD", "This disc has no DVD menu"), Toast.LENGTH_LONG).show(); return }
        startActivity(Intent(this, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_MENU, true))
    }

    private fun askRip() {
        val modes = ArrayList<Pair<String, String>>()
        when {
            DiscSession.mediaKind == "DVD-Video" -> {
                modes += L.s("القرص كامل (ISO) — مع القوائم والإضافات، %.1f GB", "Whole disc (ISO) — with menus and extras, %.1f GB").f(DiscSession.volumeSectors * 2048 / 1e9) to RipActivity.MODE_ISO
                mainTitle()?.let { modes += L.s("الفيلم الرئيسي فقط (MPG) — %.1f GB، كل الأصوات والترجمات", "Main movie only (MPG) — %.1f GB, all audio and subtitles").f(it.sizeBytes / 1e9) to RipActivity.MODE_MAIN }
                if (DiscSession.titles.size > 1) modes += L.s("كل العناوين (ملف MPG لكل عنوان)", "All titles (one MPG per title)") to RipActivity.MODE_ALL
            }
            DiscSession.titles.any { it.audioCd } -> modes += L.s("كل المقاطع (WAV بجودة القرص)", "All tracks (WAV, disc quality)") to RipActivity.MODE_ALL
            else -> modes += L.s("كل الملفات", "All files") to RipActivity.MODE_ALL
        }
        AlertDialog.Builder(this, R.style.DialogTheme).setTitle(L.s("وش تبي تنسخ؟", "What do you want to copy?"))
            .setItems(modes.map { it.first }.toTypedArray()) { _, i -> askRipDestination(modes[i].second) }
            .setNegativeButton(L.s("إلغاء", "Cancel"), null).show()
    }

    private var pendingRipMode = ""

    private fun askRipDestination(mode: String) {
        val dests = RipActivity.destinations(this)
        val labels = dests.map { it.first }.toMutableList()
        val canPick = RipActivity.canPickFolder(this)
        if (canPick) labels += L.s("📁  اختيار مجلد آخر…", "📁  Choose another folder…")
        AlertDialog.Builder(this, R.style.DialogTheme).setTitle(L.s("وين تبي تحفظ النسخة؟", "Where should the copy go?"))
            .setItems(labels.toTypedArray()) { _, i ->
                if (i < dests.size) {
                    if (i > 0 || dests.size == 1) Toast.makeText(this, L.s("تنحفظ في Android/data/${packageName}/files/DiscPlayer\nانقلها لمكان ثاني قبل حذف التطبيق", "Saved in Android/data/${packageName}/files/DiscPlayer\nMove it elsewhere before uninstalling the app"), Toast.LENGTH_LONG).show()
                    startActivity(Intent(this, RipActivity::class.java).putExtra(RipActivity.MODE, mode).putExtra(RipActivity.DEST_PATH, dests[i].second))
                } else {
                    pendingRipMode = mode
                    runCatching { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 41) }
                        .onFailure { Toast.makeText(this, L.s("اختيار المجلد غير متاح على هذا الجهاز", "Choosing a folder isn't available on this TV"), Toast.LENGTH_LONG).show() }
                }
            }
            .setNegativeButton(L.s("إلغاء", "Cancel"), null).show()
    }

    @Deprecated("Activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == 41 && resultCode == RESULT_OK && uri != null) {
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            startActivity(Intent(this, RipActivity::class.java).putExtra(RipActivity.MODE, pendingRipMode).putExtra(RipActivity.DEST_TREE, uri.toString()))
        }
    }
    private fun searchOnlineSubtitles() {
        val main = mainTitle() ?: return
        val query = if (main.isFile) main.displayName else currentTitleName.ifBlank { movieTitle.text.toString() }
        val langs = arrayOf(L.s("ترجمة عربية", "Arabic subtitles"), L.s("ترجمة إنجليزية", "English subtitles"))
        AlertDialog.Builder(this, R.style.DialogTheme).setTitle(L.s("تحميل ترجمة لـ «$query»", "Subtitles for “$query”"))
            .setItems(langs) { _, i ->
                OnlineSubs.pick(this, query, if (i == 0) "ar" else "en", main) {
                    Toast.makeText(this, L.s("تم ✓ الترجمة بتشتغل تلقائياً مع الفيلم", "Done ✓ The subtitles will play automatically with the movie"), Toast.LENGTH_LONG).show()
                    renderSubtitleChoices(main)
                }
            }.setNegativeButton(L.s("إلغاء", "Cancel"), null).show()
    }
    private fun renderSubtitleChoices(t: DiscTitle) {
        subtitleRow.removeAllViews()
        val langs = listOf("إيقاف") + t.subs.map { it.substringBefore(" ·") }.distinct() +
            (if (OnlineSubs.saved(this, t) != null) listOf("المحمّلة") else emptyList())
        if (subtitleLanguage !in langs) subtitleLanguage = AppPrefs.defaultSubs(this).let { d -> if (d in langs) d else if ("العربية" in langs && d != "إيقاف") "العربية" else "إيقاف" }
        langs.forEach { lang ->
            val button = action(if (lang == subtitleLanguage) "${L.lang(lang)} ✓" else L.lang(lang), 20, lang == subtitleLanguage) {
                subtitleLanguage = lang
                for (i in 0 until subtitleRow.childCount) {
                    val v = subtitleRow.getChildAt(i) as TextView
                    val value = v.tag as String
                    v.text = if (value == lang) "${L.lang(value)} ✓" else L.lang(value)
                    glass(v, value == lang)
                }
            }.apply { tag = lang }
            subtitleRow.addView(button, LinearLayout.LayoutParams(px(157), px(43)).apply { marginEnd = px(10) })
        }
    }

    private fun setStatus(icon: String, title: String, detail: String, busy: Boolean) = runOnUiThread {
        heroPanel.visibility = View.GONE
        statusPanel.visibility = View.VISIBLE
        bgImage.animate().alpha(0f).setDuration(300).start()
        statusIcon.text = icon
        statusTitle.text = title
        statusDetail.text = detail
        spinner.visibility = if (busy) View.VISIBLE else View.GONE
        statusEject.visibility = if (DiscSession.scsi != null) View.VISIBLE else View.GONE
        updateDriveChip()
        refreshLibrary()
    }

    // ------------------------------------------------------------ library

    private fun refreshLibrary() {
        if (!::libraryRow.isInitialized) return
        val items = if (statusPanel.visibility == View.VISIBLE) Library.list(this) else emptyList()
        val show = items.isNotEmpty()
        libraryHeader.visibility = if (show) View.VISIBLE else View.GONE
        libraryScroll.visibility = if (show) View.VISIBLE else View.GONE
        (statusPanel.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            val want = if (show) px(250) else 0
            if (lp.bottomMargin != want) { lp.bottomMargin = want; statusPanel.layoutParams = lp }
        }
        statusIcon.textSize = if (show) 52f else 76f
        libraryRow.removeAllViews()
        items.forEach { libraryRow.addView(libraryCard(it)) }
    }

    private fun libraryCard(e: Library.Entry): View {
        val card = FrameLayout(this).apply {
            glass(this)
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
            setOnClickListener {
                AlertDialog.Builder(this@MainActivity, R.style.DialogTheme)
                    .setTitle(e.title)
                    .setMessage(L.s("أدخل القرص في القارئ للمتابعة", "Insert the disc in the drive to continue") + if (e.progress in 0.02f..0.97f) L.s(" من ${(e.progress * 100).toInt()}٪.", " from ${(e.progress * 100).toInt()}%.") else ".")
                    .setPositiveButton(L.s("حسناً", "OK"), null)
                    .setNeutralButton(L.s("إزالة من السجل", "Remove from history")) { _, _ -> Library.remove(this@MainActivity, e.label); refreshLibrary() }
                    .show()
            }
        }
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; alpha = 0.85f }
        card.addView(img, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        if (e.posterUrl.isNotBlank()) net.execute {
            val b = runCatching { MovieLookup.poster(this, e.posterUrl) }.getOrNull()
            if (b != null) runOnUiThread { img.setImageBitmap(b) }
        } else card.addView(sized(Ui.text(this, if (e.kind == "Audio CD") "🎵" else "💿", 40f), 46).apply { gravity = Gravity.CENTER },
            FrameLayout.LayoutParams(MATCH_PARENT, px(110)))
        card.addView(View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xF00B0D12.toInt(), 0x200B0D12))
        }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.BOTTOM; setPadding(px(14), px(10), px(14), px(14)) }
        texts.addView(sized(Ui.text(this, e.title, 18f, bold = true), 19).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        val ago = (System.currentTimeMillis() - e.lastPlayed) / 86_400_000L
        texts.addView(sized(Ui.text(this, when { ago <= 0 -> L.s("اليوم", "Today"); ago == 1L -> L.s("أمس", "Yesterday"); else -> L.s("قبل $ago يوم", "$ago days ago") }, 13f, Ui.TEXT_SOFT), 15))
        card.addView(texts, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        if (e.progress in 0.02f..0.97f) {
            card.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000; progress = (e.progress * 1000).toInt()
                progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
                layoutDirection = View.LAYOUT_DIRECTION_LTR
            }, FrameLayout.LayoutParams(MATCH_PARENT, px(6), Gravity.BOTTOM))
        }
        card.layoutParams = LinearLayout.LayoutParams(px(250), px(170)).apply { marginEnd = px(15) }
        return card
    }

    private fun updateDriveChip() {
        val s = DiscSession.scsi
        driveChip.text = if (s != null) L.s("● القارئ متصل", "● Drive connected") else if (intent.getBooleanExtra("demo", false)) L.s("عرض تجريبي", "Demo") else L.s("لا يوجد قارئ", "No drive")
        driveChip.setTextColor(if (s != null) Ui.GREEN else Ui.SUB)
        val r = DiscSession.rpc
        if (s != null && r != null && r.rpc2) {
            val disc = DiscSession.discRegions.let { if (it.isEmpty() || it.size >= 8) L.s("كل المناطق", "All regions") else it.joinToString(L.s("، ", ", ")) }
            regionChip.text = L.s("🌍  منطقة القارئ: ${if (r.unset) "غير مضبوطة" else r.region}  ·  القرص: $disc", "🌍  Drive region: ${if (r.unset) "not set" else r.region}  ·  Disc: $disc")
            regionChip.setTextColor(if (DiscSession.regionProblem) Ui.GOLD else Ui.SUB)
            regionChip.visibility = View.VISIBLE
        } else regionChip.visibility = View.GONE
    }

    private fun showNoDrive() =
        setStatus("🔌", L.s("وصّل قارئ الأقراص", "Connect the disc drive"), L.s("وصّل القارئ بمنفذ USB في التلفاز. إذا كان الكيبل برأسين وصّل الاثنين.", "Plug the drive into a USB port on the TV. If the cable has two plugs, connect both."), false)

    private fun showTitles() = runOnUiThread {
        val main = mainTitle() ?: return@runOnUiThread
        statusPanel.visibility = View.GONE
        heroPanel.visibility = View.VISIBLE
        updateDriveChip()
        refreshLibrary()
        menuButton.visibility = if (DiscSession.mediaKind == "DVD-Video" && DiscImage.supported && DiscSession.keyRanges.isNotEmpty()) View.VISIBLE else View.GONE

        discTypeChip.text = DiscSession.mediaKind
        val label = DiscSession.label
        val name = if (main.isFile) null else MovieLookup.savedName(this, label) ?: MovieLookup.cleanLabel(label)
        val eps = DiscSession.titles.count { it.episode > 0 }
        discBadge.text = listOfNotNull(
            if (DiscSession.encrypted) L.s("📀  DVD أصلي · تم فك الحماية", "📀  Original DVD · Protection removed") else L.s("📀  ${DiscSession.mediaKind} · تم العثور على القرص", "📀  ${DiscSession.mediaKind} · Disc found"),
            if (eps > 0) L.s("$eps حلقات", "$eps episodes") else null,
        ).joinToString("  ·  ")
        playButton.text = if (eps > 0) L.s("▶   الحلقة 1", "▶   Episode 1") else L.s("▶   تشغيل", "▶   Play")
        movieTitle.text = if (main.isFile) main.displayName else (name ?: label.replace('_', ' ')).ifBlank { L.s("فيلم DVD", "DVD movie") }.titleCase()
        currentTitleName = name ?: movieTitle.text.toString()
        plot.text = ""
        arTitle.text = movieTitle.text
        arTitle.visibility = View.VISIBLE
        renderSubtitleChoices(main)
        poster.setImageDrawable(null)
        poster.alpha = 0f
        posterBmp = null
        posterHolder.visibility = View.VISIBLE
        bgImage.alpha = 0f
        fillMeta(main, null)

        if (DiscSession.regionProblem) {
            val r = DiscSession.rpc
            warning.text = if (L.en) "⚠  Drive region ${if (r?.unset == true) "not set" else "${r?.region}"}, disc is region " +
                "${DiscSession.discRegions.joinToString(", ")}. Set it or the movie won't play."
            else "⚠  منطقة القارئ ${if (r?.unset == true) "غير مضبوطة" else "${r?.region}"} والقرص للمنطقة " +
                "${DiscSession.discRegions.joinToString("، ")}. اضبطها وإلا الفيلم ما يشتغل."
            warning.visibility = View.VISIBLE
            regionButton.visibility = View.VISIBLE
        } else {
            warning.visibility = View.GONE
            regionButton.visibility = View.GONE
        }

        extrasHeader.text = if (eps > 0) L.s("الحلقات", "Episodes") else L.s("عناوين أخرى في القرص", "More titles on this disc")
        refreshCards()

        (if (DiscSession.regionProblem) regionButton else playButton).requestFocus()
        if (!intent.getBooleanExtra("demo", false))
            Library.update(this, label, title = if (main.isFile && !main.audioCd) label.replace('_', ' ') else movieTitle.text.toString(), kind = DiscSession.mediaKind)
        DiscSession.displayTitle = if (DiscSession.mediaKind == "Audio CD") "" else movieTitle.text.toString()
        if (name != null) lookup(name)
        if (DiscSession.mediaKind == "Audio CD") lookupAlbum()
    }

    /** Audio CD: album, artist, track names and cover from MusicBrainz. */
    private fun lookupAlbum() {
        val toc = DiscSession.cdToc
        if (toc.isEmpty()) return
        val gen = ++lookupGen
        net.execute {
            val album = runCatching { MusicBrainz.lookup(toc) }.onFailure { DLog.add("musicbrainz: $it") }.getOrNull()
            DLog.add("musicbrainz -> ${album?.title ?: "not found"}")
            val cover = album?.coverUrl?.takeIf { it.isNotBlank() }?.let { runCatching { MovieLookup.poster(this, it) }.getOrNull() }
            runOnUiThread {
                if (gen != lookupGen || destroyed || album == null) return@runOnUiThread
                val tracks = DiscSession.titles.filter { it.audioCd }
                tracks.forEachIndexed { i, t -> album.tracks.getOrNull(i)?.takeIf { it.isNotBlank() }?.let { t.trackName = it } }
                DiscSession.displayTitle = album.title
                DiscSession.artist = album.artist
                arTitle.text = album.title
                movieTitle.text = album.artist
                currentTitleName = album.title
                plot.text = tracks.take(6).joinToString("  ·  ") { "${it.id}. ${it.displayName}" } + if (tracks.size > 6) "  …" else ""
                metaRow.removeAllViews()
                listOfNotNull(album.year.takeIf { it.isNotBlank() }, L.s("${tracks.size} مقطع", "${tracks.size} tracks"),
                    "⏱ ${Ui.formatTime(tracks.sumOf { it.durationMs })}").forEach {
                    metaRow.addView(sized(chip(it), 21), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = px(12) })
                }
                if (cover != null) {
                    posterBmp = cover
                    DiscSession.poster = cover
                    DiscSession.backdrop = cover
                    posterHolder.visibility = View.GONE
                    poster.scaleType = ImageView.ScaleType.CENTER_CROP
                    poster.setImageBitmap(cover)
                    poster.animate().alpha(1f).setDuration(500).start()
                    bgImage.setImageBitmap(cover)
                    bgImage.animate().alpha(0.6f).setDuration(800).start()
                }
                refreshCards()
                Library.update(this, DiscSession.label, title = "${album.title} — ${album.artist}", kind = "Audio CD", posterUrl = album.coverUrl)
            }
        }
    }

    private fun fillMeta(t: DiscTitle, m: MovieInfo?) {
        metaRow.removeAllViews()
        val items = mutableListOf<String>()
        m?.year?.takeIf { it.isNotBlank() }?.let { items += it }
        if (t.durationMs > 0) items += "⏱ ${Ui.formatTime(t.durationMs)}"
        m?.genre?.takeIf { it.isNotBlank() }?.let { items += it }
        if (t.audio.any { "5.1" in it }) items += "5.1"
        items.forEach {
            metaRow.addView(sized(chip(it), 21), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = px(12) })
        }
    }

    private fun lookup(name: String) {
        val gen = ++lookupGen
        net.execute {
            val key = getSharedPreferences("artwork", 0).getString("tmdb", "") ?: ""
            val m = runCatching { MovieLookup.search(name, key) }.getOrNull()
            val bmp = m?.let { runCatching { MovieLookup.poster(this, it.posterUrl) }.getOrNull() }
            val blur = m?.takeIf { it.backdropUrl.isNotBlank() }?.let { runCatching { MovieLookup.poster(this, it.backdropUrl) }.getOrNull() } ?: bmp
            DLog.add("poster lookup '$name' -> ${m?.title ?: "not found"}")
            runOnUiThread {
                if (gen != lookupGen || destroyed) return@runOnUiThread
                val main = mainTitle() ?: return@runOnUiThread
                if (m != null) {
                    movieTitle.text = m.title
                    currentTitleName = m.title
                    DiscSession.displayTitle = m.arabicTitle.ifBlank { m.title }
                    if (!intent.getBooleanExtra("demo", false))
                        Library.update(this, DiscSession.label, title = m.arabicTitle.ifBlank { m.title }, posterUrl = m.posterUrl)
                    arTitle.text = m.arabicTitle.ifBlank { m.title }
                    arTitle.visibility = View.VISIBLE
                    plot.text = m.plot
                    if (L.en) {
                        // English interface: English name big, Arabic name under it, English summary.
                        arTitle.text = m.title
                        movieTitle.text = m.arabicTitle.ifBlank { "" }
                        plot.text = m.englishPlot.ifBlank { m.plot }
                    }
                    fillMeta(main, m)
                }
                if (bmp != null) {
                    posterBmp = bmp
                    refreshCards()
                    poster.scaleType = if (bmp.width > bmp.height) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
                    posterHolder.visibility = View.GONE
                    poster.setImageBitmap(bmp)
                    poster.animate().alpha(1f).setDuration(500).start()
                    DiscSession.poster = bmp
                    DiscSession.backdrop = blur
                    bgImage.setImageBitmap(blur)
                    bgImage.animate().alpha(0.85f).setDuration(800).start()
                }
            }
        }
    }

    private fun blurred(b: Bitmap): Bitmap {
        val small = Bitmap.createScaledBitmap(b, 16, 24, true)
        val mid = Bitmap.createScaledBitmap(small, 64, 96, true)
        return Bitmap.createScaledBitmap(mid, 320, 480, true)
    }

    private fun mainTitle(): DiscTitle? =
        DiscSession.titles.firstOrNull { it.isMain } ?: DiscSession.titles.firstOrNull { it.episode == 1 } ?: DiscSession.titles.firstOrNull()

    private fun String.titleCase() = split(' ').joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }

    private fun refreshCards() {
        val main = mainTitle() ?: return
        val r = Resume.get(this, main)
        playButton.text = L.s("تشغيل  ▶", "▶  Play")
        continueButton.text = if (r > 0) L.s("متابعة  ◉", "◉  Resume") else L.s("متابعة  ◉", "◉  Resume")
        continueButton.isEnabled = r > 0
        continueButton.isFocusable = r > 0
        continueButton.alpha = if (r > 0) 1f else .55f
        val hadFocus = extrasRow.findFocus()?.let { extrasRow.indexOfChild(it) } ?: -1
        extrasRow.removeAllViews()
        val others = DiscSession.titles.filter { it !== main || it.episode > 0 }
        extrasHeader.visibility = if (others.isEmpty()) View.GONE else View.VISIBLE
        others.forEach { extrasRow.addView(extraCard(it)) }
        if (hadFocus >= 0 && hadFocus < extrasRow.childCount) extrasRow.getChildAt(hadFocus).requestFocus()
    }

    /** Wide card with the poster as artwork, title, duration and how far it was watched. */
    private fun extraCard(t: DiscTitle): View {
        val w = px(263)
        val h = px(148)
        val card = FrameLayout(this).apply {
            glass(this)
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            clipToOutline = true
            setOnClickListener { play(t) }
        }
        posterBmp?.let { b ->
            card.addView(ImageView(this).apply {
                setImageBitmap(b)
                scaleType = ImageView.ScaleType.CENTER_CROP
                alpha = 0.8f
            }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        card.addView(View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xF00B0D12.toInt(), 0x400B0D12))
        }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            setPadding(dp(18), dp(12), dp(18), dp(14))
        }
        texts.addView(sized(Ui.text(this, t.displayName, 19f, bold = true), 21).apply { maxLines = 1 })
        texts.addView(sized(Ui.text(this, Ui.formatTime(t.durationMs), 14f, Ui.TEXT_SOFT), 17))
        card.addView(texts, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val r = Resume.get(this, t)
        if (r > 0 && t.durationMs > 0) {
            val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = (r * 1000 / t.durationMs).toInt().coerceIn(0, 1000)
                progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
                layoutDirection = View.LAYOUT_DIRECTION_LTR
            }
            card.addView(bar, FrameLayout.LayoutParams(MATCH_PARENT, dp(6), Gravity.BOTTOM))
        }
        card.layoutParams = LinearLayout.LayoutParams(w, h).apply { marginEnd = px(15) }
        return card
    }

    private fun askName() {
        val input = EditText(this).apply {
            setText(movieTitle.text)
            inputType = InputType.TYPE_CLASS_TEXT
            setSelectAllOnFocus(true)
        }
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle(L.s("اكتب اسم الفيلم (بالإنجليزي) لجلب صورته", "Type the movie name (in English) to fetch its artwork"))
            .setView(input)
            .setPositiveButton(L.s("بحث", "Search")) { _, _ ->
                val n = input.text.toString().trim()
                if (n.isNotEmpty()) {
                    MovieLookup.saveName(this, DiscSession.label, n)
                    movieTitle.text = n
                    lookup(n)
                }
            }
            .setNegativeButton(L.s("إلغاء", "Cancel"), null)
            .show()
    }

    private fun play(t: DiscTitle, restart: Boolean = false) {
        if (DiscSession.server == null) return
        startActivity(Intent(this, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_VTS, t.id).putExtra("restart", restart).putExtra("subtitle_language", subtitleLanguage))
    }

    /** Sample disc used only for screenshots (adb: --ez demo true). */
    private fun loadDemo() {
        DiscSession.mediaKind = "DVD-Video"
        DiscSession.label = intent.getStringExtra("label") ?: "NIGHT_OF_THE_LIVING_DEAD"
        DiscSession.encrypted = true
        DiscSession.titles = listOf(
            DiscTitle(1, listOf(Extent(0, 2_400_000)), 5_760_000,
                listOf("الإنجليزية · AC3 · 5.1", "العربية · AC3 · ستيريو"), listOf("العربية", "الإنجليزية", "الفرنسية")).apply {
                isMain = true
                chapters = (0 until 12).map { Chapter(it + 1, it * 480_000L, it * 200_000L * 2048) }
            },
            DiscTitle(3, listOf(Extent(0, 210_000)), 725_000, listOf("الإنجليزية · AC3 · ستيريو"), emptyList()),
            DiscTitle(4, listOf(Extent(0, 40_000)), 154_000, listOf("الإنجليزية · AC3 · ستيريو"), emptyList()),
            DiscTitle(5, listOf(Extent(0, 90_000)), 312_000, listOf("الإنجليزية · AC3 · ستيريو"), emptyList()),
        )
        DiscSession.titles.forEachIndexed { i, t -> t.id = i + 1 }
        showTitles()
        intent.getStringExtra("play_url")?.let { url ->
            startActivity(Intent(this, PlayerActivity::class.java).putExtras(intent).putExtra(PlayerActivity.EXTRA_VTS, 1).putExtra("url", url))
        }
    }

    // ----------------------------------------------------------- USB flow

    /**
     * Opening a device for SCSI detaches Android's own storage driver, which would unmount a USB stick.
     * So: devices already found not to be drives are skipped, drive-looking ones go first, and while a
     * stick is mounted only drive-looking devices are tried (a full search needs "إعادة الفحص").
     */
    private fun connect(searchAll: Boolean = false) {
        if (DiscSession.scsi != null) { waitAndLoad(); return }
        pending.clear()
        val storage = getSharedPreferences("usb", 0).getStringSet("storage", emptySet()) ?: emptySet()
        val all = usb.deviceList.values.filter { UsbScsi.hasMassStorage(it) && usbId(it) !in storage }
        val stickMounted = removableMounted()
        val list = all.sortedByDescending { looksOptical(it) }.filter { searchAll || !stickMounted || looksOptical(it) }
        pending.addAll(list)
        if (pending.isEmpty()) {
            if (all.isNotEmpty() || stickMounted) setStatus("🔌", L.s("وصّل قارئ الأقراص", "Connect the disc drive"),
                L.s("الفلاشة موصّلة وتقدر تشغّل منها من زر «الفلاشة».\nإذا وصّلت قارئ وما ظهر، اضغط إعادة الفحص.", "A USB stick is connected; play from it with the “USB” button.\nIf you connected a drive and it doesn't show up, press Rescan."), false)
            else showNoDrive()
            return
        }
        setStatus("🔍", L.s("جاري البحث عن القارئ…", "Looking for the drive…"), "", true)
        nextDevice()
    }

    private fun nextDevice() {
        val d = pending.removeFirstOrNull()
        if (d == null) {
            if (DiscSession.scsi == null)
                setStatus("⚠️", L.s("ما لقيت قارئ أقراص", "No disc drive found"), L.s("تأكد من توصيل القارئ ووافق على صلاحية USB، ثم اضغط إعادة الفحص.", "Check the drive is connected and allow the USB permission, then press Rescan."), false)
            return
        }
        if (usb.hasPermission(d)) { probe(d); return }
        setStatus("🔐", L.s("اسمح للتطبيق باستخدام القارئ", "Allow the app to use the drive"), L.s("اضغط \"موافق\" في الرسالة اللي ظهرت.", "Press \"OK\" in the message that appeared."), true)
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_PERMISSION).setPackage(packageName), flags)
        usb.requestPermission(d, pi)
    }

    private fun usbId(d: UsbDevice) = "%04x:%04x".f(d.vendorId, d.productId)

    private fun looksOptical(d: UsbDevice): Boolean {
        val n = listOfNotNull(d.manufacturerName, d.productName).joinToString(" ").lowercase()
        return Regex("dvd|cd-?r|bd-?r|blu|optical|odd|writer|burner|recorder|super ?multi|tsst|hl-dt|pioneer|lite-?on|asus|slim").containsMatchIn(n)
    }

    private fun removableMounted(): Boolean = Build.VERSION.SDK_INT >= 24 && runCatching {
        getSystemService(android.os.storage.StorageManager::class.java).storageVolumes.any { it.isRemovable && it.state == android.os.Environment.MEDIA_MOUNTED }
    }.getOrDefault(false)

    private fun probe(device: UsbDevice) {
        worker.execute {
            val s = runCatching { UsbScsi.open(usb, device) }.getOrNull()
            if (s == null) {
                // Not a CD/DVD/BD drive (USB stick or hard disk): never open it again.
                val p = getSharedPreferences("usb", 0)
                p.edit().putStringSet("storage", (p.getStringSet("storage", emptySet()) ?: emptySet()) + usbId(device)).apply()
                DLog.add("usb ${usbId(device)} is not an optical drive, skipped from now on")
                runOnUiThread { nextDevice() }; return@execute
            }
            DiscSession.scsi = s
            pending.clear()
            waitAndLoadOnWorker(generation)
        }
    }

    private fun waitAndLoad() {
        val gen = ++generation
        worker.execute { waitAndLoadOnWorker(gen) }
    }

    /** Waits for a disc, unlocks it and lists its titles. Runs on [worker]. */
    private fun waitAndLoadOnWorker(gen: Int) {
        val s = DiscSession.scsi ?: return
        setStatus("⏳", L.s("جاري تجهيز القارئ…", "Preparing the drive…"), "", true)
        while (!destroyed && gen == generation) {
            when (s.testUnitReady()) {
                UsbScsi.Ready.READY -> break
                UsbScsi.Ready.NO_DISC -> setStatus("💿", L.s("أدخل قرص الفيلم", "Insert a disc"), L.s("أدخل قرص فيديو أو صوت أو بيانات في القارئ.", "Insert a video, audio or data disc in the drive."), false)
                UsbScsi.Ready.BUSY -> setStatus("⏳", L.s("جاري قراءة القرص…", "Reading the disc…"), L.s("القارئ يدوّر القرص، لحظات.", "The drive is spinning up, one moment."), true)
                UsbScsi.Ready.GONE -> { DiscSession.reset(); showNoDrive(); return }
            }
            Thread.sleep(1000)
        }
        if (destroyed || gen != generation) return

        val scan = runCatching { MediaDisc.scan(s) }.getOrNull()
        if (scan != null && scan.kind != "DVD-Video" && scan.titles.isNotEmpty()) {
            if (destroyed || gen != generation) return
            DiscSession.loadFiles(scan.kind, scan.label, scan.titles)
            showTitles()
            return
        }
        if (scan == null || scan.kind != "DVD-Video") {
            val toc = runCatching { s.tocEntries() }.getOrDefault(emptyList())
            val tracks = runCatching { s.audioTracks() }.getOrDefault(emptyList())
            if (tracks.isNotEmpty()) {
                if (destroyed || gen != generation) return
                val cdLabel = MusicBrainz.discId(toc)?.let { "AUDIO_CD_" + it.take(8).uppercase() } ?: "AUDIO_CD"
                DiscSession.loadFiles("Audio CD", cdLabel, tracks.map { (n, extent) ->
                    DiscTitle(0, listOf(extent), extent.sectors * 1000 / 75, emptyList(), emptyList(),
                        fileName = L.s("المقطع $n.wav", "Track $n.wav"), audioCd = true)
                })
                DiscSession.cdToc = toc
                showTitles()
                return
            }
        }
        DiscSession.rpc = s.rpcState()
        DiscSession.discRegions = s.discRegions()
        DLog.add("drive: ${s.vendor} ${s.product}, ${DiscSession.rpc ?: "no RPC info"}")
        DLog.add("disc regions: ${DiscSession.discRegions}")

        s.limitSpeed()
        setStatus("🔓", L.s("جاري فتح القرص…", "Opening the disc…"), L.s("التعرف على القرص وفك حماية الأفلام الأصلية.", "Identifying the disc and removing movie protection."), true)
        if (!DvdNative.nativeOpen(s)) {
            setStatus("⚠️", L.s("تعذّر فتح القرص", "Couldn't open the disc"), DvdNative.nativeError(), false)
            return
        }
        try {
            DiscSession.loadDisc()
        } catch (e: Exception) {
            Log.e(TAG, "parse failed", e)
            DLog.add("parse failed: ${e.message}")
            DiscSession.closeDisc()
            setStatus("⚠️", L.s("هذا ليس قرص أفلام DVD", "This is not a DVD movie disc"), L.s("لم يتم العثور على وسائط مدعومة أو تعذرت القراءة. (${e.message})", "No supported media found, or the disc couldn't be read. (${e.message})"), false)
            return
        }
        if (DiscSession.titles.isEmpty()) {
            setStatus("⚠️", L.s("ما فيه أفلام على القرص", "No movies on this disc"), "", false)
            return
        }
        DLog.add("disc '${DiscSession.label}' CSS=${DiscSession.encrypted}, ${DiscSession.titles.size} titles")
        showTitles()
    }

    private fun askRegion() {
        val s = DiscSession.scsi ?: return
        val r = DiscSession.rpc
        val regions = DiscSession.discRegions.ifEmpty { listOf(2) }
        val target = if (2 in regions) 2 else regions.first()
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle(L.s("ضبط منطقة القارئ على $target؟", "Set the drive region to $target?"))
            .setMessage(if (L.en) "A DVD drive plays movies of one region only. This disc is region ${regions.joinToString(", ")} (Gulf = 2).\n\n" +
                "The region can be changed a limited number of times (left: ${r?.changesLeft ?: "?"}). After the last change it is locked for good."
                else "قارئ DVD يشغّل أفلام منطقة وحدة فقط. هذا القرص للمنطقة ${regions.joinToString("، ")} (الخليج = 2).\n\n" +
                "تغيير المنطقة مسموح عدد محدود من المرات (المتبقي: ${r?.changesLeft ?: "?"}). بعد آخر مرة تثبت المنطقة نهائياً.")
            .setPositiveButton(L.s("اضبط", "Set")) { _, _ ->
                worker.execute {
                    val ok = s.setRegion(target)
                    runOnUiThread {
                        Toast.makeText(this, if (ok) L.s("تم ضبط المنطقة $target", "Region set to $target") else L.s("فشل ضبط المنطقة: ${s.senseText()}", "Setting the region failed: ${s.senseText()}"), Toast.LENGTH_LONG).show()
                        rescan()
                    }
                }
            }
            .setNegativeButton(L.s("إلغاء", "Cancel"), null)
            .show()
    }

    private fun rescan() {
        generation++
        worker.execute { DiscSession.closeDisc() }
        if (DiscSession.scsi == null) connect(searchAll = true) else waitAndLoad()
    }

    private fun eject() {
        val s = DiscSession.scsi ?: return
        generation++
        setStatus("⏏", L.s("جاري إخراج القرص…", "Ejecting the disc…"), "", true)
        worker.execute {
            DiscSession.closeDisc()
            s.loadOrEject(true)
            Thread.sleep(1500)
            runOnUiThread { waitAndLoad() }
        }
    }
}
