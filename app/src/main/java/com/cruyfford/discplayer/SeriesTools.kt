package com.cruyfford.discplayer

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.ln

/**
 * Whole-series helpers:
 *  - Arabic subtitles for every episode at once (download, translate, line up with the sound).
 *  - Finding the intro (the same opening song in every episode) by comparing the episodes' sound.
 */
object SeriesTools {

    // ------------------------------------------------------------------ intro

    private const val BIN = 100L          // ms per fingerprint step
    private const val SCAN = 420_000L     // look for the intro in the first 7 minutes
    private const val MIN_RUN = 150       // intro at least 15 s
    private const val MAX_RUN = 1800      // and at most 3 min

    private fun introPrefs(c: Context) = c.getSharedPreferences("intro", 0)

    /** Where the intro starts and ends in [f] (ms), if it was found. */
    fun introFor(c: Context, f: File): Pair<Long, Long>? =
        introPrefs(c).getString(f.absolutePath, null)?.split(',')?.mapNotNull { it.toLongOrNull() }
            ?.takeIf { it.size == 2 && it[1] > it[0] }?.let { it[0] to it[1] }

    /**
     * Listens to the start of each episode and finds the part that sounds the same in neighbouring episodes (the intro song).
     * Saves start/end per episode; returns how many episodes got an intro.
     */
    fun detectIntros(c: Context, videos: List<File>, progress: (Int, Int) -> Unit, cancelled: () -> Boolean): Int {
        if (videos.size < 2) return 0
        val codes = arrayOfNulls<IntArray>(videos.size)
        videos.forEachIndexed { i, v ->
            if (cancelled()) return 0
            codes[i] = runCatching { fingerprint(v, cancelled) }.onFailure { DLog.add("intro: ${v.name}: $it") }.getOrNull()
            progress(i + 1, videos.size)
        }
        val found = arrayOfNulls<Pair<Long, Long>>(videos.size)
        val strength = IntArray(videos.size)
        for (i in 0 until videos.size - 1) {
            if (cancelled()) return 0
            val a = codes[i] ?: continue
            val b = codes[i + 1] ?: continue
            val m = match(a, b) ?: continue
            val (startA, endA, d) = m
            val len = endA - startA
            if (len > strength[i]) { strength[i] = len; found[i] = startA * BIN to (endA + 1) * BIN }
            if (len > strength[i + 1]) { strength[i + 1] = len; found[i + 1] = (startA + d) * BIN to (endA + d + 1) * BIN }
        }
        val e = introPrefs(c).edit()
        var n = 0
        videos.forEachIndexed { i, v ->
            found[i]?.let { (s, en) -> e.putString(v.absolutePath, "$s,$en"); n++; DLog.add("intro: ${v.name} ${s / 1000}s–${en / 1000}s") }
        }
        e.apply()
        return n
    }

    /** Longest stretch where the two fingerprints agree (same music): (start in a, end in a, shift to b). */
    private fun match(a: IntArray, b: IntArray): Triple<Int, Int, Int>? {
        val pop = IntArray(16) { Integer.bitCount(it) }
        var best: Triple<Int, Int, Int>? = null
        var bestLen = 0
        val win = 30
        val agree = IntArray(maxOf(a.size, b.size))
        for (d in -a.size..b.size) {
            // a[i] lines up with b[i + d]
            val i0 = maxOf(0, -d)
            val i1 = minOf(a.size, b.size - d)
            val n = i1 - i0
            if (n < MIN_RUN) continue
            for (k in 0 until n) agree[k] = 4 - pop[(a[i0 + k] xor b[i0 + k + d]) and 15]
            // 3-second average of agreeing bits must stay at 3 of 4 or more.
            var sum = 0
            var run = 0
            var runStart = 0
            for (k in 0 until n) {
                sum += agree[k]
                if (k >= win) sum -= agree[k - win]
                val good = k >= win - 1 && sum >= 3 * win
                if (good) {
                    if (run == 0) runStart = k - win + 1
                    run = k - runStart + 1
                    if (run > bestLen && run <= MAX_RUN) { bestLen = run; best = Triple(i0 + runStart + win / 2, i0 + k - 10, d) } // trim the averaging edges
                } else run = 0
            }
        }
        return best?.takeIf { bestLen >= MIN_RUN }
    }

    /** 4-bit sound fingerprint every 100 ms: whether the energy rose in four frequency bands. */
    private fun fingerprint(video: File, cancelled: () -> Boolean): IntArray? {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(video.absolutePath)
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
            val fmt = ex.getTrackFormat(track)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: return null
            ex.selectTrack(track)
            val dec = MediaCodec.createDecoderByType(mime)
            codec = dec
            dec.configure(fmt, null, null, 0)
            dec.start()
            val bins = (SCAN / BIN).toInt()
            val energy = Array(4) { DoubleArray(bins) }
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var channels = fmt.intOr(MediaFormat.KEY_CHANNEL_COUNT, 2)
            var rate = fmt.intOr(MediaFormat.KEY_SAMPLE_RATE, 48000)
            var floatPcm = false
            var c1 = 0.0; var c2 = 0.0; var c3 = 0.0
            fun coef(fc: Double) = exp(-2 * Math.PI * fc / (rate / 2.0))
            var a1 = coef(300.0); var a2 = coef(1000.0); var a3 = coef(3000.0)
            var l1 = 0.0; var l2 = 0.0; var l3 = 0.0
            val deadline = System.currentTimeMillis() + 90_000
            while (!cancelled() && System.currentTimeMillis() < deadline) {
                if (!inputDone) {
                    val i = dec.dequeueInputBuffer(0)
                    if (i >= 0) {
                        val n = ex.readSampleData(dec.getInputBuffer(i)!!, 0)
                        if (n < 0 || ex.sampleTime > SCAN * 1000) { dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else { dec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = dec.dequeueOutputBuffer(info, if (inputDone) 10_000 else 1_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = dec.outputFormat
                    channels = of.intOr(MediaFormat.KEY_CHANNEL_COUNT, channels)
                    rate = of.intOr(MediaFormat.KEY_SAMPLE_RATE, rate)
                    floatPcm = of.intOr(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT) == AudioFormat.ENCODING_PCM_FLOAT
                    a1 = coef(300.0); a2 = coef(1000.0); a3 = coef(3000.0)
                } else if (o >= 0) {
                    if (info.size > 0) {
                        val buf = dec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                        val ch = channels.coerceAtLeast(1)
                        val frames = info.size / ((if (floatPcm) 4 else 2) * ch)
                        val startMs = info.presentationTimeUs / 1000.0
                        var f = 0
                        while (f < frames) {
                            val idx = f * ch
                            var v = 0.0
                            for (k in 0 until ch) {
                                v += if (floatPcm) buf.getFloat(info.offset + (idx + k) * 4).toDouble() * 32768
                                else buf.getShort(info.offset + (idx + k) * 2).toDouble()
                            }
                            v /= ch
                            l1 = a1 * l1 + (1 - a1) * v
                            l2 = a2 * l2 + (1 - a2) * v
                            l3 = a3 * l3 + (1 - a3) * v
                            val b = ((startMs + f * 1000.0 / rate) / BIN).toInt()
                            if (b in 0 until bins) {
                                c1 = l2 - l1; c2 = l3 - l2; c3 = v - l3
                                energy[0][b] += l1 * l1; energy[1][b] += c1 * c1; energy[2][b] += c2 * c2; energy[3][b] += c3 * c3
                            }
                            f += 2
                        }
                    }
                    dec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
            if (cancelled()) return null
            val used = (0 until bins).lastOrNull { energy[0][it] > 0 || energy[3][it] > 0 } ?: return null
            if (used < MIN_RUN * 2) return null
            val code = IntArray(used + 1)
            for (k in 0 until 4) {
                var prev = ln(energy[k][0] + 1.0)
                for (i in 0..used) {
                    val e = ln(energy[k][i] + 1.0)
                    if (e > prev) code[i] = code[i] or (1 shl k)
                    prev = e
                }
            }
            return code
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            ex.release()
        }
    }

    private fun MediaFormat.intOr(k: String, d: Int): Int = if (containsKey(k)) runCatching { getInteger(k) }.getOrDefault(d) else d

    // ------------------------------------------------------------------ subtitles

    class SubsReport(var had: Int = 0, var exact: Int = 0, var translated: Int = 0, var synced: Int = 0, var failed: Int = 0)

    private fun hasArabic(v: File) = SubTranslate.sidecars(v).any { SubTranslate.looksArabic(it) }

    /** "Dragon.Ball.Super.E05.1080p" → "dragon ball super 05" for the name search. */
    private fun query(v: File): String {
        val s = v.nameWithoutExtension.replace(Regex("[._\\-\\[\\]()]+"), " ")
        val ep = Regex("(?i)(?:s\\d{1,2})?\\s*e?p?\\s*(\\d{1,4})\\b").findAll(s).lastOrNull()?.groupValues?.get(1)
        val name = s.replace(Regex("(?i)\\b(19|20)\\d\\d\\b.*$|\\b(2160p|1080p|720p|480p|x26[45]|hevc|bluray|web.?dl|webrip|hdtv)\\b.*$"), "")
            .replace(Regex("(?i)\\b(s\\d{1,2}e\\d{1,4}|e\\d{1,4}|ep\\s*\\d{1,4})\\b"), "").replace(Regex("\\d+\\s*$"), "").trim()
        return listOfNotNull(name.ifBlank { null }, ep?.trimStart('0')?.ifBlank { "0" }).joinToString(" ").lowercase()
    }

    /** Saves [text file f] as the episode's Arabic subtitle: next to the video if the USB is writable, else in the app. */
    private fun keep(c: Context, v: File, f: File) {
        val side = File(v.parentFile, v.nameWithoutExtension + ".ar.srt")
        val ok = runCatching { f.copyTo(side, overwrite = true); true }.getOrDefault(false)
        val t = DiscTitle(0, listOf(Extent(0, 0)), 0, emptyList(), emptyList(), fileName = v.absolutePath, exactBytes = v.length())
        OnlineSubs.remember(c, t, if (ok) side else f)
    }

    /**
     * Arabic subtitles for every episode in [videos]: an exact match for the file (hash) first, else the English one
     * translated to Arabic; lined up with the sound when it wasn't an exact match.
     */
    fun subtitles(c: Context, videos: List<File>, sync: Boolean, progress: (Int, Int, String) -> Unit, cancelled: () -> Boolean): SubsReport {
        val r = SubsReport()
        videos.forEachIndexed { i, v ->
            if (cancelled()) return r
            progress(i, videos.size, v.name)
            if (hasArabic(v)) { r.had++; return@forEachIndexed }
            runCatching {
                // 1. Arabic made for this exact file.
                val exactAr = OnlineSubs.search(c, "", "ar", v).firstOrNull { it.matched }
                val gotExact = if (exactAr == null) null else exactAr.fetch()?.takeIf { it.size > 20 }?.let { OnlineSubs.store(c, it, exactAr.format, "ar") }
                if (gotExact != null) { keep(c, v, gotExact); r.exact++; return@runCatching }
                // 2. English: next to the file, exact match, or by name; then translate.
                var exact = false
                val en = SubTranslate.sidecars(v).firstOrNull()
                    ?: OnlineSubs.search(c, "", "en", v).firstOrNull { it.matched }?.let { m -> exact = true; m.fetch()?.takeIf { it.size > 20 }?.let { OnlineSubs.store(c, it, m.format, "en") } }
                    ?: OnlineSubs.search(c, query(v), "en").firstOrNull()?.let { m -> m.fetch()?.takeIf { it.size > 20 }?.let { OnlineSubs.store(c, it, m.format, "en") } }
                    ?: OnlineSubs.search(c, query(v), "ar").firstOrNull()?.let { m -> m.fetch()?.takeIf { it.size > 20 }?.let { OnlineSubs.store(c, it, m.format, "ar") } }
                if (en == null) { r.failed++; return@runCatching }
                var ar = if (SubTranslate.looksArabic(en)) en else SubTranslate.toArabic(c, en, { _, _ -> }, cancelled).also { r.translated++ }
                // 3. Not made for this file: line it up with the speech.
                if (sync && !exact && SubTranslate.sidecars(v).none { it == en }) {
                    val cues = SubSync.read(ar)
                    val fit = SubSync.autoAlign(v, cues, 0, {}, cancelled)
                    if (fit != null && (fit.offsetMs != 0L || fit.scale != 1.0)) { ar = SubSync.retimed(c, cues, fit.scale, fit.offsetMs, v.name); r.synced++ }
                }
                keep(c, v, ar)
            }.onFailure { r.failed++; DLog.add("series subs ${v.name}: $it") }
        }
        progress(videos.size, videos.size, "")
        return r
    }
}

/** TV dialogs around [SeriesTools]: progress, cancel, and a short report. */
object SeriesActions {
    fun menu(a: android.app.Activity, title: String, videos: List<File>, open: () -> Unit) {
        android.app.AlertDialog.Builder(a, R.style.DialogTheme)
            .setTitle(title)
            .setItems(arrayOf(
                L.s("▶  فتح", "▶  Open"),
                L.s("💬  ترجمة عربية لكل الحلقات (${videos.size})", "💬  Arabic subtitles for all ${videos.size} episodes"),
                L.s("⏩  اكتشاف المقدمة تلقائياً", "⏩  Find the intro automatically"),
            )) { _, i ->
                when (i) {
                    0 -> open()
                    1 -> subtitles(a, videos)
                    2 -> intros(a, videos)
                }
            }.show()
    }

    private fun running(a: android.app.Activity, title: String, onCancel: () -> Unit) =
        android.app.AlertDialog.Builder(a, R.style.DialogTheme).setTitle(title).setMessage("…")
            .setNegativeButton(L.s("إلغاء", "Cancel")) { _, _ -> onCancel() }.setCancelable(false).show()

    fun subtitles(a: android.app.Activity, videos: List<File>) {
        android.app.AlertDialog.Builder(a, R.style.DialogTheme)
            .setTitle(L.s("ترجمة عربية لكل الحلقات", "Arabic subtitles for every episode"))
            .setMessage(L.s("يدوّر ترجمة عربية مطابقة لكل حلقة، ولو ما لقى يترجم الإنجليزية للعربي. المزامنة بالصوت أدق لكن تاخذ دقيقة تقريباً لكل حلقة.",
                "Finds Arabic subtitles made for each episode, otherwise translates the English ones. Syncing with the sound is more accurate but takes about a minute per episode."))
            .setPositiveButton(L.s("مع مزامنة بالصوت", "With sound sync")) { _, _ -> runSubs(a, videos, true) }
            .setNeutralButton(L.s("بدون مزامنة (أسرع)", "Without sync (faster)")) { _, _ -> runSubs(a, videos, false) }
            .setNegativeButton(L.s("إلغاء", "Cancel"), null).show()
    }

    private fun runSubs(a: android.app.Activity, videos: List<File>, sync: Boolean) {
        var cancelled = false
        val dlg = running(a, L.s("جاري تجهيز الترجمات…", "Preparing subtitles…")) { cancelled = true }
        kotlin.concurrent.thread(name = "SeriesSubs") {
            val r = SeriesTools.subtitles(a, videos, sync, { i, n, name ->
                a.runOnUiThread { dlg.setMessage(if (name.isBlank()) "$n / $n" else L.s("الحلقة ${i + 1} من $n\n$name", "Episode ${i + 1} of $n\n$name")) }
            }, { cancelled || a.isFinishing })
            a.runOnUiThread {
                if (dlg.isShowing) dlg.dismiss()
                if (cancelled || a.isFinishing) return@runOnUiThread
                android.app.AlertDialog.Builder(a, R.style.DialogTheme)
                    .setTitle(L.s("خلصت الترجمات ✓", "Subtitles done ✓"))
                    .setMessage(L.s(
                        "مطابقة لنسختك: ${r.exact}\nمترجمة للعربي: ${r.translated}\nمضبوطة بالصوت: ${r.synced}\nكانت جاهزة: ${r.had}\nما لقيت لها: ${r.failed}",
                        "Exact match: ${r.exact}\nTranslated: ${r.translated}\nSynced: ${r.synced}\nAlready had Arabic: ${r.had}\nNot found: ${r.failed}"))
                    .setPositiveButton("OK", null).show()
            }
        }
    }

    fun intros(a: android.app.Activity, videos: List<File>) {
        if (videos.size < 2) { android.widget.Toast.makeText(a, L.s("يحتاج حلقتين على الأقل", "Needs at least two episodes"), android.widget.Toast.LENGTH_LONG).show(); return }
        var cancelled = false
        val dlg = running(a, L.s("جاري البحث عن المقدمة…", "Looking for the intro…")) { cancelled = true }
        kotlin.concurrent.thread(name = "SeriesIntro") {
            val n = runCatching {
                SeriesTools.detectIntros(a, videos, { i, t -> a.runOnUiThread { dlg.setMessage(L.s("يسمع الحلقة $i من $t", "Listening to episode $i of $t")) } }, { cancelled || a.isFinishing })
            }.onFailure { DLog.add("intro failed: $it") }.getOrDefault(0)
            a.runOnUiThread {
                if (dlg.isShowing) dlg.dismiss()
                if (cancelled || a.isFinishing) return@runOnUiThread
                val first = videos.firstNotNullOfOrNull { SeriesTools.introFor(a, it) }
                android.app.AlertDialog.Builder(a, R.style.DialogTheme)
                    .setTitle(if (n > 0) L.s("لقيت المقدمة ✓", "Intro found ✓") else L.s("ما لقيت مقدمة مشتركة", "No shared intro found"))
                    .setMessage(if (n > 0) L.s("في $n من ${videos.size} حلقة. زر «تخطي المقدمة» بيطلع وقتها ويقفز لنهايتها.", "In $n of ${videos.size} episodes. “Skip intro” will appear during it and jump to its end.") +
                        (first?.let { "\n" + L.s("مثال: من ${Ui.formatTime(it.first)} إلى ${Ui.formatTime(it.second)}", "e.g. ${Ui.formatTime(it.first)} to ${Ui.formatTime(it.second)}") } ?: "")
                    else L.s("الحلقات ما فيها نفس الأغنية في أول 7 دقايق، أو صوتها ما انقرأ.", "The episodes don't share the same song in their first 7 minutes, or the sound couldn't be read."))
                    .setPositiveButton("OK", null).show()
            }
        }
    }
}
