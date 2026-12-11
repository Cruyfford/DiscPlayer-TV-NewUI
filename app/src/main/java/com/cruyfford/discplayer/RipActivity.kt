package com.cruyfford.discplayer

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.DocumentsContract
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.io.File
import java.io.OutputStream
import kotlin.concurrent.thread

/**
 * Copies the disc to a USB stick / hard disk or internal storage:
 * whole DVD as a decrypted ISO (menus and extras kept), DVD titles as MPG (all audio and
 * subtitle tracks kept), Audio CD tracks as WAV, or the files of a data disc.
 */
class RipActivity : Activity() {

    companion object {
        const val MODE = "mode"
        const val MODE_ISO = "iso"
        const val MODE_MAIN = "main"
        const val MODE_ALL = "all"
        const val DEST_PATH = "dest_path"
        const val DEST_TREE = "dest_tree"

        /** Where the copy can go: (label, path or tree uri, is tree). */
        fun destinations(c: Context): List<Triple<String, String, Boolean>> {
            val out = ArrayList<Triple<String, String, Boolean>>()
            val dirs = c.getExternalFilesDirs(null).filterNotNull()
            dirs.forEachIndexed { i, d ->
                val removable = runCatching { Environment.isExternalStorageRemovable(d) }.getOrDefault(i > 0)
                val free = runCatching { StatFs(d.path).availableBytes }.getOrDefault(0L)
                val name = if (removable || i > 0) L.s("💾  فلاشة / هارديسك USB", "💾  USB stick / hard disk") else L.s("📱  ذاكرة الجهاز", "📱  TV storage")
                out += Triple(L.s("$name  (متاح %.1f GB)", "$name  (%.1f GB free)").f(free / 1e9), d.absolutePath, false)
            }
            return out
        }

        fun canPickFolder(c: Context) =
            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).resolveActivity(c.packageManager) != null
    }

    private lateinit var head: TextView
    private lateinit var info: TextView
    private lateinit var bar: ProgressBar
    private lateinit var button: TextView
    @Volatile private var cancelled = false
    @Volatile private var running = false
    private var wake: PowerManager.WakeLock? = null

    private class Job(val name: String, val bytes: Long, val write: (OutputStream, (Long) -> Unit) -> Unit)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ui.fullscreen(window)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val c = this
        val root = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(Ui.dp(c, 80), Ui.dp(c, 40), Ui.dp(c, 80), Ui.dp(c, 40))
            background = android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Ui.BG_TOP, Ui.BG_BOTTOM))
        }
        root.addView(Ui.text(c, "💿", 64f).apply { gravity = Gravity.CENTER })
        head = Ui.text(c, L.s("جاري التجهيز…", "Getting ready…"), 28f, bold = true).apply { gravity = Gravity.CENTER }
        root.addView(head, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = Ui.dp(c, 8) })
        bar = ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        root.addView(bar, LinearLayout.LayoutParams(Ui.dp(c, 700), Ui.dp(c, 14)).apply { topMargin = Ui.dp(c, 28) })
        info = Ui.text(c, "", 18f, Ui.SUB).apply { gravity = Gravity.CENTER }
        root.addView(info, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = Ui.dp(c, 16) })
        button = Ui.button(c, L.s("إلغاء النسخ", "Cancel copy"), false) { onBack() }
        root.addView(button, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = Ui.dp(c, 32) })
        setContentView(root)
        button.requestFocus()

        val jobs = jobs(intent.getStringExtra(MODE) ?: MODE_MAIN)
        if (jobs.isEmpty()) { finishWith(L.s("ما فيه شي للنسخ", "Nothing to copy"), ""); return }
        val total = jobs.sumOf { it.bytes }
        val path = intent.getStringExtra(DEST_PATH)
        val tree = intent.getStringExtra(DEST_TREE)?.let { Uri.parse(it) }
        if (path != null) {
            val free = runCatching { StatFs(path).availableBytes }.getOrDefault(Long.MAX_VALUE)
            if (free < total + 32L * 1024 * 1024) {
                finishWith(L.s("المساحة ما تكفي", "Not enough space"), L.s("تحتاج %.2f GB والمتاح %.2f GB.", "Needs %.2f GB, %.2f GB free.").f(total / 1e9, free / 1e9)); return
            }
        }
        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DiscPlayer:rip").apply { acquire(6 * 3600_000L) }
        running = true
        thread(name = "Rip") { run(jobs, total, path, tree) }
    }

    private fun safeName(s: String) = s.replace(Regex("[\\\\/:*?\"<>|]"), " ").replace(Regex("\\s+"), " ").trim().ifBlank { "disc" }

    private fun discName(): String = safeName(DiscSession.displayTitle.ifBlank { DiscSession.label.replace('_', ' ') })

    private fun jobs(mode: String): List<Job> {
        val titles = DiscSession.titles
        val base = discName()
        return when {
            mode == MODE_ISO -> {
                val sectors = DiscSession.volumeSectors
                if (sectors <= 0) emptyList() else listOf(Job("$base.iso", sectors * 2048) { out, step ->
                    val buf = ByteArray(32 * 2048)
                    var lba = 0L
                    while (lba < sectors && !cancelled) {
                        val n = minOf(32L, sectors - lba).toInt()
                        val got = DiscSession.readImage(lba, n, buf)
                        if (got <= 0) throw java.io.IOException("read failed at sector $lba")
                        out.write(buf, 0, got * 2048); step(got * 2048L); lba += got
                    }
                })
            }
            titles.any { it.audioCd } -> titles.filter { it.audioCd }.map { t ->
                Job("%02d. %s.wav".f(t.id, safeName(t.displayName)), t.sizeBytes) { out, step -> writeAudio(t, out, step) }
            }
            titles.any { it.isFile } -> titles.filter { it.isFile }.let { if (mode == MODE_MAIN) it.take(1) else it }.map { t ->
                Job(safeName(t.fileName.substringAfterLast('/')), t.sizeBytes) { out, step -> writeFile(t, out, step) }
            }
            else -> {
                val list = if (mode == MODE_MAIN) listOfNotNull(titles.firstOrNull { it.isMain } ?: titles.firstOrNull())
                else titles.filter { !it.playAll }
                list.map { t ->
                    val n = if (list.size == 1) base else "$base - ${safeName(t.displayName)}"
                    Job("$n.mpg", t.sizeBytes) { out, step -> writeTitle(t, out, step) }
                }
            }
        }
    }

    private fun writeTitle(t: DiscTitle, out: OutputStream, step: (Long) -> Unit) {
        val buf = ByteArray(32 * 2048)
        for (e in t.extents) {
            var done = 0L
            while (done < e.sectors && !cancelled) {
                val n = minOf(32L, e.sectors - done).toInt()
                val got = DiscSession.read(e.lba + done, n, buf, t.keyStart)
                if (got <= 0) throw java.io.IOException("read failed at sector ${e.lba + done}")
                out.write(buf, 0, got * 2048); step(got * 2048L); done += got
            }
        }
    }

    private fun writeFile(t: DiscTitle, out: OutputStream, step: (Long) -> Unit) {
        val s = DiscSession.scsi ?: throw java.io.IOException("drive gone")
        val buf = ByteArray(32 * 2048)
        var left = t.sizeBytes
        var lba = t.extents.first().lba
        while (left > 0 && !cancelled) {
            val n = minOf(32L, (left + 2047) / 2048).toInt()
            if (s.readData(lba, n, buf) != n) throw java.io.IOException("read failed at sector $lba")
            val bytes = minOf(left, n * 2048L).toInt()
            out.write(buf, 0, bytes); step(bytes.toLong()); left -= bytes; lba += n
        }
    }

    private fun writeAudio(t: DiscTitle, out: OutputStream, step: (Long) -> Unit) {
        val s = DiscSession.scsi ?: throw java.io.IOException("drive gone")
        val size = t.sizeBytes
        val h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt((size - 8).toInt()).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1.toShort())
            .putShort(2.toShort()).putInt(44100).putInt(176400).putShort(4.toShort()).putShort(16.toShort())
            .put("data".toByteArray()).putInt((size - 44).toInt())
        out.write(h.array()); step(44)
        val buf = ByteArray(16 * 2352)
        val e = t.extents.first()
        var done = 0L
        while (done < e.sectors && !cancelled) {
            val n = minOf(16L, e.sectors - done).toInt()
            var got = s.readAudio(e.lba + done, n, buf)
            if (got != n) got = s.readAudio(e.lba + done, n, buf)
            if (got != n) { java.util.Arrays.fill(buf, 0); DLog.add("rip: audio read failed at ${e.lba + done}, silence written") }
            out.write(buf, 0, n * 2352); step(n * 2352L); done += n
        }
    }

    private fun open(path: String?, tree: Uri?, name: String): Pair<OutputStream, String> {
        if (path != null) {
            val dir = File(path, "DiscPlayer").apply { mkdirs() }
            val f = File(dir, name)
            return f.outputStream().buffered(1 shl 20) to f.absolutePath
        }
        val t = tree ?: throw java.io.IOException("no destination")
        val parent = DocumentsContract.buildDocumentUriUsingTree(t, DocumentsContract.getTreeDocumentId(t))
        val mime = when (name.substringAfterLast('.').lowercase()) {
            "iso" -> "application/x-iso9660-image"; "wav" -> "audio/x-wav"; "mpg" -> "video/mpeg"; else -> "application/octet-stream"
        }
        val doc = DocumentsContract.createDocument(contentResolver, parent, mime, name) ?: throw java.io.IOException("cannot create $name")
        val os = contentResolver.openOutputStream(doc) ?: throw java.io.IOException("cannot write $name")
        return os.buffered(1 shl 20) to name
    }

    private fun run(jobs: List<Job>, total: Long, path: String?, tree: Uri?) {
        val started = System.currentTimeMillis()
        var written = 0L
        var lastUi = 0L
        var where = ""
        try {
            jobs.forEachIndexed { i, job ->
                if (cancelled) return@forEachIndexed
                runOnUiThread { head.text = L.s("جاري النسخ", "Copying") + " (${i + 1}/${jobs.size})\n${job.name}" }
                val (out, file) = open(path, tree, job.name)
                where = if (path != null) File(file).parent ?: file else L.s("المجلد المختار", "the chosen folder")
                out.use { o ->
                    job.write(o) { n ->
                        written += n
                        val now = System.currentTimeMillis()
                        if (now - lastUi > 500) {
                            lastUi = now
                            val secs = (now - started) / 1000.0
                            val speed = if (secs > 0) written / secs else 0.0
                            val eta = if (speed > 0) ((total - written) / speed).toLong() * 1000 else 0
                            runOnUiThread {
                                bar.progress = (written * 1000 / total.coerceAtLeast(1)).toInt()
                                info.text = L.s("%.2f / %.2f GB  ·  %.1f MB/ث  ·  متبقي %s", "%.2f / %.2f GB  ·  %.1f MB/s  ·  %s left").f(written / 1e9, total / 1e9, speed / 1e6, Ui.formatTime(eta))
                            }
                        }
                    }
                }
                if (cancelled && path != null) File(file).delete()
            }
            if (cancelled) finishWith(L.s("تم إلغاء النسخ", "Copy cancelled"), "")
            else finishWith(L.s("تم النسخ ✓", "Copy complete ✓"), L.s("حُفظ في: $where\nالمدة: ", "Saved in: $where\nTime: ") + Ui.formatTime(System.currentTimeMillis() - started))
        } catch (e: Exception) {
            DLog.add("rip failed: $e")
            val big = written >= 4_000_000_000L || (e.message ?: "").contains("EFBIG") || (e.message ?: "").contains("too large", true)
            finishWith(L.s("تعذّر النسخ", "Copy failed"), if (big) L.s("الفلاشة بنظام FAT32 وما تقبل ملفات أكبر من 4GB.\nاستخدم فلاشة بنظام exFAT أو NTFS، أو انسخ «الفيلم الرئيسي» بدل القرص كامل.", "The USB stick is FAT32, which can't hold files over 4 GB.\nUse an exFAT or NTFS stick, or copy the “main movie” instead of the whole disc.")
                else (e.message ?: e.toString()))
        } finally {
            running = false
            runCatching { wake?.release() }
        }
    }

    private fun finishWith(title: String, msg: String) = runOnUiThread {
        running = false
        head.text = title
        info.text = msg
        if (title.startsWith(L.s("تم النسخ", "Copy complete"))) bar.progress = 1000
        button.text = L.s("رجوع", "Back")
        button.setOnClickListener { finish() }
        button.requestFocus()
    }

    private fun onBack() {
        if (!running) { finish(); return }
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle(L.s("إيقاف النسخ؟", "Stop copying?"))
            .setMessage(L.s("الملف اللي ما اكتمل بينحذف.", "The unfinished file will be deleted."))
            .setPositiveButton(L.s("إيقاف", "Stop")) { _, _ -> cancelled = true; info.text = L.s("جاري الإيقاف…", "Stopping…") }
            .setNegativeButton(L.s("متابعة النسخ", "Keep copying"), null).show()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) { onBack(); return true }
        if (event.keyCode == KeyEvent.KEYCODE_BACK) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        cancelled = true
        runCatching { if (wake?.isHeld == true) wake?.release() }
        super.onDestroy()
    }
}
