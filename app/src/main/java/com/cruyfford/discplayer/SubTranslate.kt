package com.cruyfford.discplayer

import android.content.Context
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Turns an English (or any language) SRT/VTT subtitle into Arabic, line by line, keeping every timing.
 * Uses Google Translate's public endpoint (no key). The result is cached, so a film is translated once.
 */
object SubTranslate {

    private class Cue(val head: List<String>, val text: String)

    /** Text subtitle files next to a film: Film.srt, Film.en.srt, Film.eng.srt… (Arabic ones first if [arabic]). */
    fun sidecars(video: File): List<File> {
        val base = video.nameWithoutExtension
        val all = video.parentFile?.listFiles()?.filter {
            it.isFile && it.extension.lowercase() in setOf("srt", "vtt") && it.name.startsWith(base, ignoreCase = true)
        } ?: emptyList()
        return all.sortedBy { f -> if (Regex("(?i)[._ -](en|eng|english)$").containsMatchIn(f.nameWithoutExtension)) 0 else 1 }
    }

    fun looksArabic(f: File): Boolean = runCatching {
        val t = f.readText().take(4000)
        t.count { it in '؀'..'ۿ' } > 40
    }.getOrDefault(false)

    private fun cacheFile(c: Context, src: File): File {
        val dir = File(c.filesDir, "subs").apply { mkdirs() }
        return File(dir, "tr_ar_${(src.absolutePath + src.length() + src.lastModified()).hashCode()}.srt")
    }

    fun cached(c: Context, src: File): File? = cacheFile(c, src).takeIf { it.isFile && it.length() > 0 }

    /** Translates [src] to Arabic. [progress] gets (done, total) cues; runs on the calling (background) thread. */
    fun toArabic(c: Context, src: File, progress: (Int, Int) -> Unit, cancelled: () -> Boolean = { false }): File {
        cached(c, src)?.let { return it }
        val cues = parse(src.readText().removePrefix("﻿"))
        if (cues.isEmpty()) throw IllegalArgumentException("No subtitle lines")
        val texts = cues.map { it.text }
        val out = arrayOfNulls<String>(texts.size)
        // Batches of lines joined by a marker line, kept under the endpoint's size limit.
        var i = 0
        while (i < texts.size) {
            if (cancelled()) throw InterruptedException()
            var j = i
            var len = 0
            while (j < texts.size && j - i < 60 && len + texts[j].length < 3500) { len += texts[j].length + 8; j++ }
            if (j == i) j = i + 1
            val chunk = texts.subList(i, j)
            val joined = chunk.joinToString("\n§\n") { it.replace("\n", " ⏎ ") }
            val translated = runCatching { translate(joined) }.getOrNull()
            val parts = translated?.split(Regex("\\n?\\s*§\\s*\\n?"))?.map { it.trim() }
            if (parts != null && parts.size == chunk.size) {
                parts.forEachIndexed { k, s -> out[i + k] = s.replace(Regex("\\s*⏎\\s*"), "\n") }
            } else {
                // The marker got lost: one line at a time for this batch.
                chunk.forEachIndexed { k, s ->
                    if (cancelled()) throw InterruptedException()
                    out[i + k] = runCatching { translate(s.replace("\n", " ⏎ ")) }.getOrNull()
                        ?.replace(Regex("\\s*⏎\\s*"), "\n") ?: s
                }
            }
            i = j
            progress(i, texts.size)
        }
        val sb = StringBuilder("﻿")
        cues.forEachIndexed { k, cue ->
            sb.append(k + 1).append('\n')
            sb.append(cue.head.last()).append('\n')
            sb.append(out[k]?.ifBlank { null } ?: cue.text).append("\n\n")
        }
        val f = cacheFile(c, src)
        f.writeText(sb.toString(), Charsets.UTF_8)
        return f
    }

    /** SRT and WebVTT cues: the timing line and the text (tags removed). */
    private fun parse(text: String): List<Cue> {
        val out = ArrayList<Cue>()
        val blocks = text.replace("\r\n", "\n").replace('\r', '\n').split(Regex("\n\\s*\n"))
        for (b in blocks) {
            val lines = b.split('\n').map { it.trimEnd() }.filter { it.isNotEmpty() }
            val t = lines.indexOfFirst { it.contains("-->") }
            if (t < 0) continue
            val timing = lines[t].replace('.', ',').let { l ->
                // WebVTT "00:01.000" (no hours) → "00:00:01,000"; drop cue settings after the times.
                Regex("(\\d{1,2}:)?\\d{2}:\\d{2},\\d{3}").findAll(l).map { m -> if (m.value.count { it == ':' } == 1) "00:" + m.value else m.value }.toList()
                    .takeIf { it.size == 2 }?.let { "${it[0]} --> ${it[1]}" } ?: l
            }
            val body = lines.drop(t + 1).joinToString("\n")
                .replace(Regex("<[^>]+>"), "").replace(Regex("\\{\\\\[^}]*\\}"), "").trim()
            if (body.isNotEmpty()) out += Cue(listOf(timing), body)
        }
        return out
    }

    private fun translate(q: String): String {
        val conn = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=ar&dt=t").openConnection() as HttpURLConnection
        conn.connectTimeout = 10000
        conn.readTimeout = 20000
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
        conn.setRequestProperty("User-Agent", "Mozilla/5.0")
        conn.outputStream.use { it.write(("q=" + URLEncoder.encode(q, "UTF-8")).toByteArray()) }
        try {
            if (conn.responseCode != 200) throw IllegalStateException("HTTP ${conn.responseCode}")
            val body = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val segs = JSONArray(body).getJSONArray(0)
            val sb = StringBuilder()
            for (k in 0 until segs.length()) segs.optJSONArray(k)?.optString(0)?.let { if (it != "null") sb.append(it) }
            return sb.toString()
        } finally {
            conn.disconnect()
        }
    }
}
