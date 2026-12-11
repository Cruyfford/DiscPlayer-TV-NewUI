package com.cruyfford.discplayer

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Subtitle timing: read/write SRT cues, shift or stretch them, and find the right timing automatically
 * by matching where people speak in the film's sound with where the subtitle lines are.
 */
object SubSync {
    class Cue(val start: Long, val end: Long, val text: String)

    /** Result of [autoAlign]: shown time = scale × subtitle time + offsetMs. */
    class Fit(val scale: Double, val offsetMs: Long, val windows: Int)

    // ------------------------------------------------------------------ files

    private val time = Regex("(?:(\\d{1,2}):)?(\\d{1,2}):(\\d{2})[,.](\\d{1,3})")

    private fun ms(m: MatchResult): Long {
        val h = m.groupValues[1].toLongOrNull() ?: 0
        val mi = m.groupValues[2].toLong()
        val s = m.groupValues[3].toLong()
        val frac = m.groupValues[4].padEnd(3, '0').take(3).toLong()
        return ((h * 60 + mi) * 60 + s) * 1000 + frac
    }

    fun read(f: File): List<Cue> {
        val text = runCatching { f.readText() }.getOrDefault("").removePrefix("﻿").replace("\r\n", "\n").replace('\r', '\n')
        val out = ArrayList<Cue>()
        for (b in text.split(Regex("\n\\s*\n"))) {
            val lines = b.split('\n').map { it.trimEnd() }.filter { it.isNotEmpty() }
            val t = lines.indexOfFirst { it.contains("-->") }
            if (t < 0) continue
            val ts = time.findAll(lines[t]).toList()
            if (ts.size < 2) continue
            val body = lines.drop(t + 1).joinToString("\n").trim()
            if (body.isNotEmpty()) out += Cue(ms(ts[0]), ms(ts[1]), body)
        }
        return out.sortedBy { it.start }
    }

    private fun stamp(t: Long): String {
        val v = t.coerceAtLeast(0)
        return "%02d:%02d:%02d,%03d".f(v / 3_600_000, v / 60_000 % 60, v / 1000 % 60, v % 1000)
    }

    /** Writes [cues] re-timed with shown = scale × t + offset, next to the app's other subtitle files. */
    fun retimed(c: Context, cues: List<Cue>, scale: Double, offsetMs: Long, tag: String): File {
        val sb = StringBuilder("﻿")
        var n = 0
        for (q in cues) {
            val s = (q.start * scale).roundToLong() + offsetMs
            val e = (q.end * scale).roundToLong() + offsetMs
            if (e <= 0) continue
            sb.append(++n).append('\n').append(stamp(s)).append(" --> ").append(stamp(e)).append('\n').append(q.text).append("\n\n")
        }
        val dir = File(c.filesDir, "subs").apply { mkdirs() }
        val f = File(dir, "sync_${tag.hashCode()}_${System.currentTimeMillis()}.srt")
        f.writeText(sb.toString(), Charsets.UTF_8)
        return f
    }

    // ------------------------------------------------------------------ OpenSubtitles hash

    /** OpenSubtitles "moviehash": size + 64-bit little-endian sum of the first and last 64 KB. */
    fun movieHash(f: File): String? = runCatching {
        val size = f.length()
        val chunk = 65536
        if (size < chunk * 2L) return null
        java.io.RandomAccessFile(f, "r").use { raf ->
            var h = size
            val buf = ByteArray(chunk)
            for (pos in longArrayOf(0L, size - chunk)) {
                raf.seek(pos)
                raf.readFully(buf)
                val bb = java.nio.ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
                repeat(chunk / 8) { h += bb.long }
            }
            "%016x".f(h)
        }
    }.getOrNull()

    // ------------------------------------------------------------------ automatic timing

    private const val BIN = 100L // ms per step
    private const val SEARCH = 90_000L // look up to ±90 s
    private const val WINDOW = 240_000L // 4 minutes of sound per sample

    /**
     * Listens to three parts of the film (start, middle, end), finds how far the subtitles are from the speech in each,
     * and returns the timing that fits all of them (also fixes 23.976 ↔ 25 fps drift). Null if the sound can't be read
     * or no clear match is found.
     */
    fun autoAlign(video: File, cues: List<Cue>, durationMs: Long, progress: (Int) -> Unit, cancelled: () -> Boolean): Fit? {
        if (cues.size < 10) return null
        val dur = durationMs.takeIf { it > 0 } ?: (cues.last().end + 60_000)
        val starts = listOf(0.08, 0.45, 0.80).map { ((dur - WINDOW) * it).toLong().coerceAtLeast(0) }.distinct()
        val sounds = ArrayList<Pair<Long, IntArray>>()
        starts.forEachIndexed { k, from ->
            if (cancelled()) return null
            val t0 = System.currentTimeMillis()
            speech(video, from, WINDOW, cancelled)?.let { sounds += from to it }
            DLog.add("subsync: read ${WINDOW / 60000} min of sound at ${from / 1000}s in ${System.currentTimeMillis() - t0} ms")
            progress((k + 1) * 90 / starts.size)
        }
        if (sounds.isEmpty()) return null
        // Try the usual frame-rate changes; keep the one whose windows agree best.
        val rates = listOf(1.0, 25.0 / 23.976, 23.976 / 25.0, 24.0 / 23.976, 23.976 / 24.0, 25.0 / 24.0, 24.0 / 25.0)
        var best: Fit? = null
        var bestScore = 0.0
        for (r in rates) {
            if (cancelled()) return null
            val res = sounds.mapNotNull { (from, sp) -> bestOffset(sp, from, cues, r) }
            if (res.isEmpty()) continue
            val med = res.map { it.first }.sorted()[res.size / 2]
            val agree = res.filter { abs(it.first - med) <= 1000 }
            val score = agree.sumOf { it.second }
            if (score > bestScore) { bestScore = score; best = Fit(r, med, agree.size) }
        }
        progress(100)
        best?.let { DLog.add("subsync: scale=${it.scale} offset=${it.offsetMs} windows=${it.windows}") }
        return best
    }

    /** Speech (1) / quiet (0) every [BIN] ms for [lenMs] of sound from [fromMs], decoded with the TV's own decoders. */
    private fun speech(video: File, fromMs: Long, lenMs: Long, cancelled: () -> Boolean): IntArray? {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(video.absolutePath)
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
            val fmt = ex.getTrackFormat(track)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: return null
            ex.selectTrack(track)
            ex.seekTo(fromMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val dec = MediaCodec.createDecoderByType(mime)
            codec = dec
            dec.configure(fmt, null, null, 0)
            dec.start()
            val bins = (lenMs / BIN).toInt()
            val energy = DoubleArray(bins)
            val count = IntArray(bins)
            val endUs = (fromMs + lenMs) * 1000
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var channels = fmt.getIntegerOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: 2
            var rate = fmt.getIntegerOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: 48000
            var floatPcm = false
            val deadline = System.currentTimeMillis() + 120_000
            while (!cancelled() && System.currentTimeMillis() < deadline) {
                if (!inputDone) {
                    val i = dec.dequeueInputBuffer(0)
                    if (i >= 0) {
                        val buf = dec.getInputBuffer(i)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0 || ex.sampleTime > endUs) {
                            dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                        } else {
                            dec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance()
                        }
                    }
                }
                val o = dec.dequeueOutputBuffer(info, if (inputDone) 10_000 else 1_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = dec.outputFormat
                    channels = of.getIntegerOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: channels
                    rate = of.getIntegerOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: rate
                    floatPcm = (of.getIntegerOrNull(MediaFormat.KEY_PCM_ENCODING) ?: AudioFormat.ENCODING_PCM_16BIT) == AudioFormat.ENCODING_PCM_FLOAT
                } else if (o >= 0) {
                    if (info.size > 0) {
                        val buf = dec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        val startMs = info.presentationTimeUs / 1000.0
                        val frames = info.size / ((if (floatPcm) 4 else 2) * channels.coerceAtLeast(1))
                        // Every 4th frame is enough for loudness.
                        var f = 0
                        while (f < frames) {
                            var v = 0.0
                            for (ch in 0 until channels) {
                                val idx = (f * channels + ch)
                                v += if (floatPcm) buf.getFloat(info.offset + idx * 4).toDouble() * 32768 else buf.getShort(info.offset + idx * 2).toDouble()
                            }
                            v /= channels
                            val t = startMs + f * 1000.0 / rate - fromMs
                            val b = (t / BIN).toInt()
                            if (b in 0 until bins) { energy[b] += v * v; count[b]++ }
                            f += 4
                        }
                    }
                    dec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
            if (cancelled()) return null
            val loud = DoubleArray(bins) { if (count[it] > 0) ln(energy[it] / count[it] + 1.0) else 0.0 }
            val heard = loud.filter { it > 0 }.sorted()
            if (heard.size < bins / 3) return null
            // Speech is the louder part of the sound track: above a level between the median and the top.
            val med = heard[heard.size / 2]
            val top = heard[(heard.size * 0.95).toInt().coerceAtMost(heard.size - 1)]
            val th = med + (top - med) * 0.2
            return IntArray(bins) { if (loud[it] > th) 1 else 0 }
        } catch (e: Exception) {
            DLog.add("subsync: sound not readable: $e")
            return null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            ex.release()
        }
    }

    private fun MediaFormat.getIntegerOrNull(k: String): Int? = if (containsKey(k)) runCatching { getInteger(k) }.getOrNull() else null

    /** The shift (ms) that best lines up subtitle lines with speech in this window, or null if not clear. */
    private fun bestOffset(speech: IntArray, fromMs: Long, cues: List<Cue>, rate: Double): Pair<Long, Double>? {
        val bins = speech.size
        val span = (SEARCH / BIN).toInt()
        // Subtitle on/off around the window, in subtitle time.
        val base = fromMs - SEARCH
        val total = bins + 2 * span
        val sub = IntArray(total)
        for (q in cues) {
            val a = ((q.start * rate - base) / BIN).toInt().coerceAtLeast(0)
            val b = ((q.end * rate - base) / BIN).toInt().coerceAtMost(total - 1)
            for (i in a..b) if (i in 0 until total) sub[i] = 1
        }
        if (sub.sum() < total / 20) return null
        val sp = IntArray(bins) { speech[it] * 2 - 1 }
        val su = IntArray(total) { sub[it] * 2 - 1 }
        val scores = IntArray(2 * span + 1)
        // offset k: film time t shows the subtitle of time t - k.
        for (k in -span..span) {
            var s = 0
            for (i in 0 until bins) s += sp[i] * su[i + span - k]
            scores[k + span] = s
        }
        val bestK = scores.indices.maxByOrNull { scores[it] }!!
        val mean = scores.average()
        val sd = sqrt(scores.sumOf { (it - mean) * (it - mean) } / scores.size).coerceAtLeast(1e-9)
        val z = (scores[bestK] - mean) / sd
        if (z < 3.0) return null
        return (bestK - span) * BIN to z
    }
}
