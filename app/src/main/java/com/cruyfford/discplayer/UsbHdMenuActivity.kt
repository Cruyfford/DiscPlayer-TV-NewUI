package com.cruyfford.discplayer

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.Toast
import org.json.JSONObject
import java.io.File

/**
 * Opens a "USB HD" folder made by USB Menu Studio PRO exactly as it was designed:
 * the menu pages (menus/pageN.png), motion background and music from media/, and the buttons from menu.json,
 * moved between with the remote. Episodes play in their original quality from episodes/.
 */
class UsbHdMenuActivity : Activity() {

    companion object {
        const val EXTRA_DIR = "dir"

        /** True if [dir] holds a menu.json this screen can show. */
        fun canOpen(dir: File): Boolean = runCatching {
            val m = JSONObject(File(dir, "menu.json").readText())
            (m.optJSONArray("pages")?.length() ?: 0) > 0 && (m.optJSONArray("episodes")?.length() ?: 0) > 0 &&
                m.optString("format", "usbhd").lowercase() in setOf("usbhd", "usb_menu_hd")
        }.getOrDefault(false)
    }

    /** outline: the button's exact shape (design pixels, from USB Menu Studio v4), or null for a rounded box. */
    private class Btn(val x: Int, val y: Int, val w: Int, val h: Int, val action: String, val label: String, val radius: Int, val outline: List<Pair<Float, Float>>?)
    /** image: the page drawn over the motion background (transparent where the motion shows); still: the whole page as one picture. */
    private class Page(val image: File?, val still: File?, val buttons: List<Btn>)

    private lateinit var dir: File
    private lateinit var stage: FrameLayout
    private lateinit var pageImage: ImageView
    private lateinit var overlay: FrameLayout
    private var motionVlc: org.videolan.libvlc.LibVLC? = null
    private var motion: org.videolan.libvlc.MediaPlayer? = null
    private var motionPlaying = false
    private var music: MediaPlayer? = null
    private var pages: List<Page> = emptyList()
    private var episodes: List<File> = emptyList()
    private var baseW = 960
    private var baseH = 540
    private var highlight = Color.parseColor("#FFD62D")
    private var pressed = Color.parseColor("#FF641E")
    private var page = 0
    private val history = ArrayList<Int>()
    private var introDone = false
    private var intro: File? = null
    private var effect = "none"
    private var buttonSound = false
    private val tones by lazy { runCatching { android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 35) }.getOrNull() }

    /** USB Menu Studio writes media as top-level keys (v1) or inside "media" (v4 USB_MENU_HD). */
    private fun mediaFile(m: JSONObject, key: String): File? =
        (m.optJSONObject("media")?.optString(key)?.takeIf { it.isNotBlank() } ?: m.optString(key).takeIf { it.isNotBlank() })
            ?.let { File(dir, it) }?.takeIf { it.isFile }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ui.fullscreen(window)
        dir = File(intent.getStringExtra(EXTRA_DIR) ?: run { finish(); return })
        if (!load()) {
            Toast.makeText(this, L.s("ملف القائمة menu.json غير صالح", "menu.json can't be read"), Toast.LENGTH_LONG).show()
            startActivity(Intent(this, FileBrowserActivity::class.java).putExtra("dir", dir.absolutePath))
            finish(); return
        }
        // Button positions are in design pixels from the top-left: keep everything left-to-right even in Arabic.
        val root = FrameLayout(this).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR }
        // The menu keeps its 16:9 design on any screen: a centred stage scaled to fit.
        stage = FrameLayout(this).apply { clipChildren = false; layoutDirection = View.LAYOUT_DIRECTION_LTR }
        val dm = resources.displayMetrics
        val scale = minOf(dm.widthPixels / baseW.toFloat(), dm.heightPixels / baseH.toFloat())
        val sw = (baseW * scale).toInt()
        val sh = (baseH * scale).toInt()
        root.addView(stage, FrameLayout.LayoutParams(sw, sh, Gravity.CENTER))

        val m = JSONObject(File(dir, "menu.json").readText())
        // Motion background (MP4, MKV, MOV, WebM, GIF…) played silently and looped by VLC, like the films.
        mediaFile(m, "motion")?.let { f ->
            runCatching {
                val layout = org.videolan.libvlc.util.VLCVideoLayout(this)
                stage.addView(layout, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.TOP or Gravity.LEFT))
                val lib = org.videolan.libvlc.LibVLC(this, arrayListOf("--no-audio", "--no-spu", "--no-osd", "--input-repeat=65535"))
                val mp = org.videolan.libvlc.MediaPlayer(lib)
                mp.attachViews(layout, null, false, false)
                mp.videoScale = org.videolan.libvlc.MediaPlayer.ScaleType.SURFACE_FILL
                val media = org.videolan.libvlc.Media(lib, f.absolutePath)
                media.addOption(":input-repeat=65535"); media.addOption(":no-audio")
                mp.media = media
                media.release()
                mp.setEventListener { e ->
                    when (e.type) {
                        org.videolan.libvlc.MediaPlayer.Event.Playing -> if (!motionPlaying) { motionPlaying = true; showPage(page, false) }
                        org.videolan.libvlc.MediaPlayer.Event.EncounteredError -> { DLog.add("usbhd: motion background failed"); motionPlaying = false; showPage(page, false) }
                    }
                }
                motionVlc = lib; motion = mp
            }.onFailure { DLog.add("usbhd: motion background: $it") }
        }
        pageImage = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_XY }
        stage.addView(pageImage, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.TOP or Gravity.LEFT))
        overlay = FrameLayout(this).apply { clipChildren = false; layoutDirection = View.LAYOUT_DIRECTION_LTR }
        stage.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.TOP or Gravity.LEFT))
        setContentView(root)

        mediaFile(m, "music")?.let { f ->
            music = runCatching {
                MediaPlayer().apply {
                    setDataSource(f.absolutePath)
                    isLooping = m.optBoolean("repeat", true)
                    prepare()
                }
            }.getOrNull()
        }
        intro = mediaFile(m, "intro")
        introDone = savedInstanceState?.getBoolean("intro_done") ?: false
        page = savedInstanceState?.getInt("page") ?: 0
        stage.post { showPage(page.coerceIn(0, pages.size - 1), false) }
        Snap.schedule(this)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("intro_done", introDone)
        outState.putInt("page", page)
    }

    private fun load(): Boolean = runCatching {
        val m = JSONObject(File(dir, "menu.json").readText())
        baseW = m.optInt("width", 960).coerceAtLeast(16)
        baseH = m.optInt("height", 540).coerceAtLeast(9)
        runCatching { highlight = Color.parseColor(m.optString("highlight", "#FFD62D")) }
        runCatching { pressed = Color.parseColor(m.optString("pressed", "#FF641E")) }
        effect = m.optString("effect", "none")
        buttonSound = m.optBoolean("button_sound", false)
        // Episodes: "episodes/01.mkv" strings (v1) or {"file": "episodes/001.mkv", "name": …} objects (v4).
        val eps = m.getJSONArray("episodes")
        episodes = (0 until eps.length()).map { i ->
            val o = eps.optJSONObject(i)
            File(dir, o?.optString("file") ?: eps.getString(i))
        }
        val ps = m.getJSONArray("pages")
        pages = (0 until ps.length()).map { i ->
            val p = ps.getJSONObject(i)
            val bs = p.optJSONArray("buttons")
            Page(
                p.optString("image").takeIf { it.isNotBlank() }?.let { File(dir, it) },
                p.optString("still").takeIf { it.isNotBlank() }?.let { File(dir, it) }?.takeIf { it.isFile },
                (0 until (bs?.length() ?: 0)).map { j ->
                    val b = bs!!.getJSONObject(j)
                    val ol = b.optJSONArray("outline")?.let { a ->
                        (0 until a.length()).mapNotNull { k -> a.optJSONArray(k)?.let { pt -> pt.optDouble(0).toFloat() to pt.optDouble(1).toFloat() } }
                    }?.takeIf { it.size >= 3 }
                    Btn(b.optInt("x"), b.optInt("y"), b.optInt("w"), b.optInt("h"), b.optString("action"), b.optString("label"), b.optInt("radius", 8), ol)
                },
            )
        }
        pages.isNotEmpty() && episodes.isNotEmpty()
    }.getOrDefault(false)

    override fun onResume() {
        super.onResume()
        if (!introDone && intro != null) {
            introDone = true
            playList(listOf(intro!!), 0)
            return
        }
        runCatching { music?.start() }
        motion?.let { if (!it.isPlaying) it.play() }
    }

    override fun onPause() {
        runCatching { if (music?.isPlaying == true) music?.pause() }
        runCatching { motion?.pause() }
        super.onPause()
    }

    override fun onDestroy() {
        runCatching { music?.release() }
        music = null
        runCatching { motion?.stop(); motion?.detachViews(); motion?.release() }
        runCatching { motionVlc?.release() }
        motion = null
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) Ui.fullscreen(window)
    }

    private fun showPage(i: Int, remember: Boolean = true) {
        if (i !in pages.indices) return
        if (stage.width == 0) { stage.post { showPage(i, remember) }; return }
        if (remember && i != page) history += page
        page = i
        val p = pages[i]
        // Over a playing motion background show the page with see-through areas; otherwise the whole picture.
        val pic = if (motionPlaying) p.image else p.still ?: p.image
        pageImage.setImageBitmap(pic?.takeIf { it.isFile }?.let { runCatching { BitmapFactory.decodeFile(it.absolutePath) }.getOrNull() })
        val hadFocus = overlay.findFocus()?.let { overlay.indexOfChild(it) } ?: -1
        overlay.removeAllViews()
        val sx = stage.width / baseW.toFloat()
        val sy = stage.height / baseH.toFloat()
        // Each button view is a little larger than the button so the glow has room around it.
        val pad = (12 * sx).toInt()
        p.buttons.forEach { b -> overlay.addView(buttonView(b, sx), FrameLayout.LayoutParams((b.w * sx).toInt() + 2 * pad, (b.h * sy).toInt() + 2 * pad, Gravity.TOP or Gravity.LEFT).apply {
            leftMargin = (b.x * sx).toInt() - pad; topMargin = (b.y * sy).toInt() - pad
        }) }
        overlay.post { overlay.getChildAt(if (hadFocus >= 0) hadFocus else 0)?.requestFocus() }
    }

    private fun buttonView(b: Btn, scale: Float): View = FocusButton(b, scale).apply {
        contentDescription = b.label
        isFocusable = true
        isClickable = true
        setOnFocusChangeListener { _, has -> if (has && buttonSound) tones?.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 40) }
        setOnClickListener {
            if (buttonSound) tones?.startTone(android.media.ToneGenerator.TONE_PROP_ACK, 80)
            act(b.action)
        }
    }

    /**
     * Draws the focus the way USB Menu Studio previews it: the button's own outline (or a rounded box) in the highlight
     * colour, with the chosen effect (glow, pulse, fire, ice, zoom, lightning, scan).
     */
    private inner class FocusButton(val b: Btn, val scale: Float) : View(this@UsbHdMenuActivity) {
        private val pad = 12 * scale
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style = android.graphics.Paint.Style.STROKE; strokeJoin = android.graphics.Paint.Join.ROUND }
        private val path = android.graphics.Path()
        private var phase = 0f
        private val anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1400; repeatCount = android.animation.ValueAnimator.INFINITE; interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { phase = it.animatedValue as Float; invalidate() }
        }

        init {
            setWillNotDraw(false)
            // Only our own outline: no grey system focus box on Android 8+.
            if (android.os.Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
        }

        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            path.reset()
            val ol = b.outline
            if (ol != null) {
                ol.forEachIndexed { i, (x, y) ->
                    val px = (x - b.x) * scale + pad
                    val py = (y - b.y) * scale + pad
                    if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                path.close()
            } else {
                val r = (b.radius * scale).coerceAtLeast(4f)
                path.addRoundRect(pad, pad, w - pad, h - pad, r, r, android.graphics.Path.Direction.CW)
            }
        }

        override fun onFocusChanged(gain: Boolean, direction: Int, prev: android.graphics.Rect?) {
            super.onFocusChanged(gain, direction, prev)
            if (gain && effect != "none") anim.start() else anim.cancel()
            if (effect == "zoom" || effect == "none") animate().scaleX(if (gain) 1.04f else 1f).scaleY(if (gain) 1.04f else 1f).setDuration(120).start()
            invalidate()
        }

        override fun setPressed(p: Boolean) { super.setPressed(p); invalidate() }

        override fun onDraw(c: android.graphics.Canvas) {
            if (!isFocused && !isPressed) return
            val base = if (isPressed) pressed else highlight
            val pulse = ((1 + kotlin.math.sin(phase * 2 * Math.PI)) / 2).toFloat()
            fun stroke(color: Int, alpha: Int, width: Float) {
                paint.color = color; paint.alpha = alpha.coerceIn(0, 255); paint.strokeWidth = width * scale; c.drawPath(path, paint)
            }
            when (effect) {
                "glow", "pulse", "fire", "ice" -> {
                    val col = when (effect) { "fire" -> Color.parseColor("#FF641E"); "ice" -> Color.parseColor("#65DBFF"); else -> base }
                    for (w in listOf(16f, 10f, 5f)) stroke(col, ((30 + 60 * pulse) * 5 / w).toInt(), w)
                    stroke(col, (110 + 145 * pulse).toInt(), 2 + 4 * pulse)
                    if (effect == "fire") {
                        paint.color = Color.parseColor("#FFB347"); paint.alpha = (60 + 130 * pulse).toInt(); paint.strokeWidth = 2 * scale
                        val left = pad; val bottom = height - pad; val bw = width - 2 * pad
                        for (k in 0 until 12) {
                            val x = left + bw * (k + .5f) / 12
                            val y = bottom - ((phase * 12 * 30 + k * 17) % 36) * scale
                            c.drawLine(x, y, x + 3 * scale, y - 8 * scale, paint)
                        }
                    }
                }
                "lightning" -> {
                    stroke(base, 255, 4f)
                    paint.color = Color.parseColor("#BDEAFF"); paint.alpha = 255; paint.strokeWidth = 3 * scale
                    val bw = width - 2 * pad
                    var px = pad; var py = pad
                    for (k in 1..10) {
                        val x = pad + bw * k / 10; val y = pad + 5 * scale * kotlin.math.sin(k * 5 + phase * 12 * 20).toFloat()
                        c.drawLine(px, py, x, y, paint); px = x; py = y
                    }
                }
                "scan" -> {
                    stroke(base, 255, 4f)
                    c.save(); c.clipPath(path)
                    paint.color = base; paint.alpha = 200; paint.strokeWidth = 5 * scale
                    val x = pad + (width - 2 * pad) * phase
                    c.drawLine(x, 0f, x, height.toFloat(), paint)
                    c.restore()
                }
                else -> stroke(base, 255, 4f)
            }
        }
    }

    private fun act(action: String) {
        when {
            action == "all" -> playList(episodes, 0)
            action.startsWith("episode:") -> action.substringAfter(':').toIntOrNull()?.let { k -> playList(episodes, (k - 1).coerceIn(0, episodes.size - 1)) }
            action.startsWith("menu:") -> action.substringAfter(':').toIntOrNull()?.let { n -> showPage(n - 1) }
        }
    }

    /** Plays [list] from [start]; the player continues with the next episode on its own. */
    private fun playList(list: List<File>, start: Int) {
        val existing = list.filter { it.isFile }
        val first = list.getOrNull(start)?.takeIf { it.isFile } ?: existing.firstOrNull() ?: run {
            Toast.makeText(this, L.s("ملف الحلقة غير موجود في الفلاشة", "The episode file isn't on the USB stick"), Toast.LENGTH_LONG).show(); return
        }
        startActivity(Intent(this, PlayerActivity::class.java)
            .putExtra(PlayerActivity.EXTRA_PATH, first.absolutePath)
            .putExtra(PlayerActivity.EXTRA_PLAYLIST, existing.map { it.absolutePath }.toTypedArray()))
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) {
                if (history.isNotEmpty()) showPage(history.removeAt(history.size - 1), false) else finish()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
