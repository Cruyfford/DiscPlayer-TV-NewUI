package com.cruyfford.discplayer

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView

/** "Send from computer": shows the address, a QR code and the code; lists files arriving over Wi-Fi. */
class UploadActivity : Activity(), UploadServer.Listener {

    private var server: UploadServer? = null
    private lateinit var list: LinearLayout
    private lateinit var empty: TextView
    private val rows = HashMap<String, Pair<TextView, ProgressBar>>()
    private fun dp(v: Int) = Ui.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ui.fullscreen(window)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val c = this
        val code = intent.getStringExtra("test_code")?.takeIf { it.length == 4 } ?: (1000..9999).random().toString() // fixed only in emulator tests
        val srv = runCatching { UploadServer(c, code, this).also { it.start() } }.getOrNull()
        server = srv
        val ip = UploadServer.address()
        val url = if (srv != null && ip != null) "http://$ip:${srv.port}" else null

        val root = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = L.dir
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Ui.BG_TOP, Ui.BG_BOTTOM))
            setPadding(dp(48), dp(36), dp(48), dp(36))
        }

        // How to connect.
        val left = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        left.addView(Ui.text(c, L.s("إرسال من الكمبيوتر", "Send from computer"), 32f, bold = true))
        left.addView(Ui.text(c, L.s("الكمبيوتر أو الجوال لازم يكون على نفس شبكة الواي فاي.", "The computer or phone must be on the same Wi-Fi."), 16f, Ui.SUB).apply { setPadding(0, dp(6), 0, dp(22)) })
        if (url == null) {
            left.addView(Ui.text(c, L.s("التلفزيون مو متصل بشبكة. وصّله بالواي فاي أو الكابل وافتح هذي الشاشة مرة ثانية.",
                "The TV isn't on a network. Connect Wi-Fi or Ethernet and open this screen again."), 20f, Ui.ACCENT, true))
        } else {
            left.addView(Ui.text(c, L.s("1. افتح في متصفح الكمبيوتر:", "1. Open in the computer's browser:"), 17f, Ui.TEXT_SOFT, true))
            left.addView(Ui.text(c, url, 32f, Ui.ACCENT, true).apply { textDirection = View.TEXT_DIRECTION_LTR; setPadding(0, dp(4), 0, dp(16)) })
            left.addView(Ui.text(c, L.s("2. اكتب الرمز:", "2. Enter the code:"), 17f, Ui.TEXT_SOFT, true))
            // Code and QR side by side so everything fits on the TV screen.
            val codeRow = Ui.row(c).apply { setPadding(0, dp(6), 0, dp(16)) }
            codeRow.addView(Ui.text(c, code, 44f, Ui.TEXT, true).apply {
                letterSpacing = 0.3f; textDirection = View.TEXT_DIRECTION_LTR
                setPadding(dp(20), dp(6), dp(20), dp(6)); background = Ui.rounded(c, Ui.CARD, 14)
            })
            qr(url)?.let { bmp ->
                val qrBox = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
                qrBox.addView(ImageView(c).apply { setImageBitmap(bmp); background = Ui.rounded(c, Color.WHITE, 12); setPadding(dp(8), dp(8), dp(8), dp(8)) },
                    LinearLayout.LayoutParams(dp(130), dp(130)))
                qrBox.addView(Ui.text(c, L.s("أو صوّره من الجوال", "or scan with a phone"), 13f, Ui.SUB).apply { setPadding(0, dp(4), 0, 0) })
                codeRow.addView(qrBox, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(28) })
            }
            left.addView(codeRow)
            left.addView(Ui.text(c, L.s("3. اختر الفلاشة والمجلد، واسحب الملفات.", "3. Pick the USB stick and folder, then drop the files."), 17f, Ui.TEXT_SOFT, true))
        }
        if (!FileBrowserActivity.hasAllFiles()) {
            left.addView(Ui.button(c, L.s("السماح بالكتابة على الفلاشة", "Allow writing to the USB stick"), true) { FileBrowserActivity.askAllFiles(this) },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(18) })
        }
        root.addView(ScrollView(c).apply { addView(left) }, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginEnd = dp(36) })

        // What is arriving.
        val right = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(c, Ui.CARD, 20)
            setPadding(dp(24), dp(22), dp(24), dp(22))
        }
        right.addView(Ui.text(c, L.s("الملفات الواصلة", "Incoming files"), 20f, bold = true))
        empty = Ui.text(c, L.s("لما تبدأ ترسل من الكمبيوتر، تطلع الملفات هنا.", "Files appear here as they arrive."), 15f, Ui.SUB).apply { setPadding(0, dp(12), 0, 0) }
        right.addView(empty)
        list = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        right.addView(ScrollView(c).apply { addView(list) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        root.addView(right, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))

        setContentView(FrameLayout(c).apply { addView(root, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)) })
        Snap.schedule(this)
    }

    override fun onDestroy() {
        server?.shutdown()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) Ui.fullscreen(window)
    }

    private fun qr(text: String): Bitmap? = runCatching {
        val m = com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, 300, 300)
        val bmp = Bitmap.createBitmap(m.width, m.height, Bitmap.Config.RGB_565)
        for (x in 0 until m.width) for (y in 0 until m.height) bmp.setPixel(x, y, if (m[x, y]) Color.BLACK else Color.WHITE)
        bmp
    }.getOrNull()

    // ------------------------------------------------------------------ server events (any thread)

    override fun started(name: String, size: Long, dir: String) = runOnUiThread {
        empty.visibility = View.GONE
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(12), 0, dp(4)) }
        box.addView(Ui.text(this, name, 16f, Ui.TEXT, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE; textDirection = View.TEXT_DIRECTION_LTR; gravity = Gravity.END })
        val status = Ui.text(this, "0%", 13f, Ui.SUB)
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
        }
        box.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, dp(8)).apply { topMargin = dp(6) })
        box.addView(status)
        list.addView(box, 0)
        rows[name] = status to bar
        status.tag = size
    }

    override fun progress(name: String, done: Long, size: Long) = runOnUiThread {
        val (st, bar) = rows[name] ?: return@runOnUiThread
        bar.progress = if (size > 0) (done * 1000 / size).toInt() else 0
        st.text = "${done * 100 / size.coerceAtLeast(1)}%  ·  ${mb(done)} / ${mb(size)}"
    }

    override fun finished(name: String, ok: Boolean, error: String?) = runOnUiThread {
        val (st, bar) = rows[name] ?: return@runOnUiThread
        if (ok) { bar.progress = 1000; st.text = L.s("تم ✓", "Done ✓"); st.setTextColor(Ui.GREEN) }
        else { st.text = error ?: L.s("فشل", "Failed"); st.setTextColor(0xFFFF7A7A.toInt()) }
    }

    private fun mb(b: Long) = if (b >= 1L shl 30) "%.2f GB".f(b / 1073741824.0) else "%.0f MB".f(b / 1048576.0)
}
