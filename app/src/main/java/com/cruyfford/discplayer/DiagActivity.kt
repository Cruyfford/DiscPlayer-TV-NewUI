package com.cruyfford.discplayer

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView

/** Live diagnostics: drive, region, disc and the libdvdcss / USB log. */
class DiagActivity : Activity() {
    private lateinit var info: TextView
    private lateinit var log: TextView
    private lateinit var result: TextView
    @Volatile private var testing = false
    @Volatile private var detached = false
    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                detached = true
                DLog.add("⚡ USB DETACHED: the drive dropped off the TV")
            } else if (i.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
                DLog.add("USB attached again")
            }
        }
    }
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val c = this
        val col = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Ui.BG_TOP, Ui.BG_BOTTOM))
            setPadding(Ui.dp(c, 40), Ui.dp(c, 24), Ui.dp(c, 40), Ui.dp(c, 16))
        }
        col.addView(Ui.text(c, L.s("🛠 تشخيص — صوّر هذي الشاشة وأرسلها", "🛠 Diagnostics — take a photo of this screen and send it"), 22f, bold = true))
        info = Ui.text(c, "", 14f, Ui.TEXT).apply {
            typeface = Typeface.MONOSPACE
            textDirection = View.TEXT_DIRECTION_LTR
            setPadding(0, Ui.dp(c, 10), 0, Ui.dp(c, 10))
        }
        log = Ui.text(c, "", 11f, Ui.SUB).apply {
            typeface = Typeface.MONOSPACE
            textDirection = View.TEXT_DIRECTION_LTR
        }
        col.addView(info, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val row = Ui.row(c)
        row.addView(Ui.button(c, L.s("🧪  اختبار القارئ", "🧪  Test the drive"), true) { runTest() })
        result = Ui.text(c, L.s("الاختبار يقرأ 40MB من القرص ويحدد هل المشكلة كهرباء أو خدش في القرص (دقيقة تقريباً).", "The test reads 40 MB from the disc and tells whether the problem is power or a scratched disc (about a minute)."), 16f, Ui.GOLD, true)
            .apply { setPaddingRelative(Ui.dp(c, 20), 0, 0, 0) }
        row.addView(result, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        col.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = Ui.dp(c, 10) })
        col.addView(log, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(col)
    }

    override fun onResume() {
        super.onResume()
        handler.post(tick)
        ContextCompat.registerReceiver(this, usbReceiver, IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED); addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        }, ContextCompat.RECEIVER_EXPORTED)
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        runCatching { unregisterReceiver(usbReceiver) }
        super.onPause()
    }

    private fun say(s: String) = runOnUiThread { result.text = s }

    /**
     * 1) Reads the sector where playback died, alone, with the drive spinning slowly.
     * 2) Reads 40 MB in a row (the drive speeds up, drawing more power).
     * A cut that happens at a different place, or the drive vanishing from USB, means power.
     */
    private fun runTest() {
        if (testing) return
        val s = DiscSession.scsi
        val t = DiscSession.titles.maxByOrNull { it.totalSectors }
        if (s == null || t == null) { say(L.s("وصّل القارئ وحط القرص أول، وارجع للشاشة هذي.", "Connect the drive and insert the disc first, then come back here.")); return }
        testing = true
        detached = false
        thread(name = "DriveTest") {
            try {
                val start = t.extents.first().lba
                val buf = ByteArray(32 * 2048)
                DLog.add("TEST start: title @$start, ${t.totalSectors} sectors")
                say(L.s("1/2: قراءة المكان اللي علق فيه التشغيل…", "1/2: Reading the spot where playback got stuck…"))
                Thread.sleep(4000) // let the drive slow down
                val spot = start + 2048
                s.consecutiveSkips = 0
                var t0 = System.currentTimeMillis()
                val single = DiscSession.read(spot, 1, buf)
                val singleOk = single == 1 && (DiscSession.scsi?.consecutiveSkips ?: 0) == 0
                DLog.add("TEST single read @$spot -> ${if (singleOk) "OK" else "FAIL"} in ${System.currentTimeMillis() - t0} ms")
                if (detached) { verdict(true, -1, singleOk); return@thread }

                say(L.s("2/2: قراءة 40MB متواصلة…", "2/2: Reading 40 MB in a row…"))
                val total = 20480L
                var pos = 0L
                var failAt = -1L
                t0 = System.currentTimeMillis()
                while (pos < total && !detached) {
                    val n = minOf(32L, total - pos).toInt()
                    s.consecutiveSkips = 0
                    val got = DiscSession.read(start + pos, n, buf)
                    if (got <= 0 || s.consecutiveSkips > 0) { failAt = start + pos; break }
                    pos += n
                    if (pos % 2048 == 0L) {
                        val secs = (System.currentTimeMillis() - t0) / 1000.0
                        DLog.add("TEST %d MB ok, %.1f MB/s".f(pos / 512, pos * 2048 / 1048576.0 / maxOf(secs, 0.1)))
                        say(L.s("2/2: قراءة متواصلة… ${pos / 512} من 40 MB", "2/2: Reading… ${pos / 512} of 40 MB"))
                    }
                }
                if (failAt >= 0) DLog.add("TEST sequential read failed at $failAt (offset ${failAt - start})")
                else DLog.add("TEST sequential 40 MB OK")
                verdict(detached, failAt - start, singleOk)
            } catch (e: Exception) {
                DLog.add("TEST error: $e")
                say(L.s("الاختبار توقف: ${e.message}", "Test stopped: ${e.message}"))
            } finally {
                testing = false
            }
        }
    }

    private fun verdict(gone: Boolean, failOffset: Long, singleOk: Boolean) {
        val alive = DiscSession.scsi?.testUnitReady() == UsbScsi.Ready.READY
        DLog.add("TEST verdict: detached=$gone failOffset=$failOffset singleOk=$singleOk driveAlive=$alive")
        say(when {
            failOffset < 0 && !gone ->
                L.s("✅ القارئ قرأ 40MB بدون مشاكل. الكهرباء كافية الحين، جرّب تشغيل الحلقة.", "✅ The drive read 40 MB without problems. Power is enough now; try playing again.")
            gone || !alive ->
                L.s("⚡ النتيجة: انقطاع كهرباء. القارئ انفصل عن التلفاز أثناء القراءة. يحتاج كهرباء أقوى (هب بشاحن أو الرأس الثاني).", "⚡ Result: power cut. The drive disconnected from the TV while reading. It needs more power (a powered hub or the second USB plug).")
            singleOk ->
                L.s("⚡ غالباً كهرباء: المكان اللي علق فيه يُقرأ عادي لحاله، والقراءة المتواصلة فشلت عند ${failOffset * 2 / 1024} MB.", "⚡ Probably power: the stuck spot reads fine on its own, but continuous reading failed at ${failOffset * 2 / 1024} MB.")
            else ->
                L.s("💿 غالباً القرص: نفس المكان ما ينقرأ حتى لحاله. نظّف القرص أو جرّب قرص ثاني.", "💿 Probably the disc: the same spot can't be read even on its own. Clean the disc or try another one.")
        })
    }

    private fun refresh() {
        val s = DiscSession.scsi
        val main = DiscSession.titles.firstOrNull { it.isMain }
        info.text = buildString {
            appendLine("App ${BuildConfig.VERSION_NAME}  |  Drive: ${s?.let { "${it.vendor} ${it.product}" } ?: "-"}")
            appendLine("Region: ${DiscSession.rpc ?: "-"}  |  Disc regions: ${DiscSession.discRegions}")
            appendLine("Disc: ${DiscSession.label}  CSS=${DiscSession.encrypted}  titles=${DiscSession.titles.size}  " +
                "main=VTS${main?.vts} ${main?.totalSectors} sect @${main?.keyStart}")
            append("Served: %.1f MB  readErrors=%d  lastRead=%d ms".f(DLog.bytesServed / 1048576.0, DLog.readErrors, DLog.lastReadMs))
        }
        log.text = DLog.tail(32).joinToString("\n")
    }
}
