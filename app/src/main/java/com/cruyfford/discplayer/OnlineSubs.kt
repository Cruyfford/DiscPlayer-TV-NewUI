package com.cruyfford.discplayer

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

/**
 * Finds and downloads subtitles from OpenSubtitles inside the app, converts them to UTF-8
 * (Arabic files are often Windows-1256) and remembers them per disc title.
 */
object OnlineSubs {
    class Result(val name: String, val language: String, val downloads: Int, val format: String,
                 val episode: String = "", val machine: Boolean = false, val matched: Boolean = false, val fetch: () -> ByteArray?)

    private const val LEGACY_UA = "VLSub 0.10.2"

    /** The key typed in Settings wins; otherwise the one built into the app. */
    fun apiKey(c: Context): String =
        c.getSharedPreferences("artwork", 0).getString("opensubtitles", "")?.takeIf { it.isNotBlank() } ?: BuildConfig.OPENSUBTITLES_KEY

    /** lang: "ar" or "en". Both OpenSubtitles services, several pages, duplicates removed. */
    fun search(c: Context, query: String, lang: String, video: File? = null): List<Result> {
        val key = apiKey(c)
        val out = ArrayList<Result>()
        // Subtitles made for this exact copy of the film (same file hash) come first: their timing fits.
        val hash = video?.let { SubSync.movieHash(it) }
        if (hash != null) {
            val size = video!!.length()
            if (key.isNotBlank()) runCatching { out += searchComHash(hash, lang, key) }.onFailure { DLog.add("opensubtitles.com hash: $it") }
            runCatching { out += searchLegacyHash(hash, size, lang) }.onFailure { DLog.add("opensubtitles.org hash: $it") }
            DLog.add("subtitles by hash $hash ($lang): ${out.size}")
        }
        if (query.isNotBlank()) {
            if (key.isNotBlank()) runCatching { out += searchCom(query, lang, key) }.onFailure { DLog.add("opensubtitles.com: $it") }
            runCatching { out += searchLegacy(query, lang) }.onFailure { DLog.add("opensubtitles.org: $it") }
        }
        DLog.add("subtitles '$query' ($lang): ${out.size} results")
        return out.sortedByDescending { it.matched }
            .distinctBy { it.name.lowercase().replace(Regex("[^a-z0-9\u0600-\u06ff]"), "") + it.episode }
            .sortedWith(compareByDescending<Result> { it.matched }.thenBy { it.episode.ifBlank { "~" } }.thenByDescending { it.downloads })
            .take(200)
    }

    private fun searchComHash(hash: String, lang: String, key: String): List<Result> {
        val h = mapOf("Api-Key" to key, "User-Agent" to "DiscPlayerTV v1.1", "Accept" to "application/json")
        val js = Net.json("https://api.opensubtitles.com/api/v1/subtitles?languages=$lang&moviehash=$hash&moviehash_match=only", h) ?: return emptyList()
        val data = js.optJSONArray("data") ?: return emptyList()
        val out = ArrayList<Result>()
        for (i in 0 until data.length()) {
            val a = data.optJSONObject(i)?.optJSONObject("attributes") ?: continue
            if (!a.optBoolean("moviehash_match", true)) continue
            val file = a.optJSONArray("files")?.optJSONObject(0) ?: continue
            val fileId = file.optLong("file_id", 0)
            if (fileId == 0L) continue
            val name = a.optString("release").ifBlank { file.optString("file_name") }
            out += Result(name, a.optString("language", lang), a.optInt("download_count"), "srt", "",
                a.optBoolean("machine_translated") || a.optBoolean("ai_translated"), true) {
                val link = Net.post("https://api.opensubtitles.com/api/v1/download", JSONObject().put("file_id", fileId).toString(), h)
                    ?.let { runCatching { JSONObject(String(it, Charsets.UTF_8)).optString("link") }.getOrNull() }
                link?.takeIf { it.isNotBlank() }?.let { Net.get(it) }
            }
        }
        return out
    }

    private fun searchLegacyHash(hash: String, size: Long, lang: String): List<Result> {
        val code = if (lang == "ar") "ara" else "eng"
        val h = mapOf("X-User-Agent" to LEGACY_UA, "User-Agent" to LEGACY_UA)
        val arr = Net.jsonArray("https://rest.opensubtitles.org/search/moviebytesize-$size/moviehash-$hash/sublanguageid-$code", h) ?: return emptyList()
        val out = ArrayList<Result>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val link = o.optString("SubDownloadLink")
            if (link.isBlank()) continue
            val fmt = o.optString("SubFormat", "srt").lowercase()
            if (fmt !in setOf("srt", "ass", "ssa", "sub", "vtt")) continue
            val name = o.optString("MovieReleaseName").ifBlank { o.optString("SubFileName") }
            out += Result(name, o.optString("LanguageName", lang), o.optString("SubDownloadsCnt").toIntOrNull() ?: 0, fmt, "",
                o.optString("SubAutoTranslation") == "1", o.optString("MatchedBy") == "moviehash") {
                Net.get(link, h)?.let { gz -> runCatching { GZIPInputStream(gz.inputStream()).use { it.readBytes() } }.getOrDefault(gz) }
            }
        }
        return out
    }

    private fun searchCom(query: String, lang: String, key: String): List<Result> {
        val h = mapOf("Api-Key" to key, "User-Agent" to "DiscPlayerTV v1.1", "Accept" to "application/json")
        val q = URLEncoder.encode(query.lowercase(), "UTF-8")
        val out = ArrayList<Result>()
        // Parameters in alphabetical order (the API redirects otherwise); up to 4 pages of 50.
        for (page in 1..4) {
        val js = Net.json("https://api.opensubtitles.com/api/v1/subtitles?languages=$lang&machine_translated=include" +
            "&order_by=download_count&page=$page&query=$q", h) ?: break
        val data = js.optJSONArray("data") ?: break
        for (i in 0 until data.length()) {
            val a = data.optJSONObject(i)?.optJSONObject("attributes") ?: continue
            val fd = a.optJSONObject("feature_details")
            val season = fd?.optInt("season_number", 0) ?: 0
            val ep = fd?.optInt("episode_number", 0) ?: 0
            val episode = if (ep > 0) "S%02dE%02d".f(season, ep) else ""
            val machine = a.optBoolean("machine_translated") || a.optBoolean("ai_translated")
            val file = a.optJSONArray("files")?.optJSONObject(0) ?: continue
            val fileId = file.optLong("file_id", 0)
            if (fileId == 0L) continue
            val name = a.optString("release").ifBlank { file.optString("file_name") }
            out += Result(name, a.optString("language", lang), a.optInt("download_count"), "srt", episode, machine) {
                val link = Net.post("https://api.opensubtitles.com/api/v1/download", JSONObject().put("file_id", fileId).toString(), h)
                    ?.let { runCatching { JSONObject(String(it, Charsets.UTF_8)).optString("link") }.getOrNull() }
                link?.takeIf { it.isNotBlank() }?.let { Net.get(it) }
            }
        }
        if (page >= js.optInt("total_pages", 1)) break
        }
        return out
    }

    private fun searchLegacy(query: String, lang: String): List<Result> {
        val code = if (lang == "ar") "ara" else "eng"
        val q = URLEncoder.encode(query.lowercase(), "UTF-8").replace("+", "%20")
        val h = mapOf("X-User-Agent" to LEGACY_UA, "User-Agent" to LEGACY_UA)
        val arr = Net.jsonArray("https://rest.opensubtitles.org/search/query-$q/sublanguageid-$code", h) ?: return emptyList()
        val out = ArrayList<Result>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val link = o.optString("SubDownloadLink")
            if (link.isBlank()) continue
            val fmt = o.optString("SubFormat", "srt").lowercase()
            if (fmt !in setOf("srt", "ass", "ssa", "sub", "vtt")) continue
            val name = o.optString("MovieReleaseName").ifBlank { o.optString("SubFileName") }
            val se = o.optString("SeriesSeason").toIntOrNull() ?: 0
            val ep = o.optString("SeriesEpisode").toIntOrNull() ?: 0
            val episode = if (ep > 0) "S%02dE%02d".f(se, ep) else ""
            out += Result(name, o.optString("LanguageName", lang), o.optString("SubDownloadsCnt").toIntOrNull() ?: 0, fmt, episode,
                o.optString("SubAutoTranslation") == "1") {
                Net.get(link, h)?.let { gz -> runCatching { GZIPInputStream(gz.inputStream()).use { it.readBytes() } }.getOrDefault(gz) }
            }
        }
        return out
    }

    /** Converts to UTF-8 (with BOM) and stores the file; returns it. */
    fun store(c: Context, bytes: ByteArray, format: String, lang: String): File {
        val text = decode(bytes, lang)
        val dir = File(c.filesDir, "subs").apply { mkdirs() }
        val f = File(dir, "sub_${System.currentTimeMillis()}.${format.ifBlank { "srt" }}")
        f.writeText("﻿" + text.removePrefix("﻿"), Charsets.UTF_8)
        return f
    }

    private fun decode(b: ByteArray, lang: String): String {
        val utf8 = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            utf8.decode(ByteBuffer.wrap(b)).toString()
        } catch (_: CharacterCodingException) {
            val cs = if (lang == "ar") "windows-1256" else "windows-1252"
            String(b, runCatching { Charset.forName(cs) }.getOrDefault(Charsets.ISO_8859_1))
        }
    }

    private fun prefKey(t: DiscTitle) = Resume.key(t)

    fun saved(c: Context, t: DiscTitle): File? =
        c.getSharedPreferences("subs", 0).getString(prefKey(t), null)?.let { File(it) }?.takeIf { it.exists() }

    fun remember(c: Context, t: DiscTitle, f: File) =
        c.getSharedPreferences("subs", 0).edit().putString(prefKey(t), f.absolutePath).apply()

    fun forget(c: Context, t: DiscTitle) =
        c.getSharedPreferences("subs", 0).edit().remove(prefKey(t)).apply()

    /** Search → pick → download → store, all with TV-friendly dialogs. [done] runs on the UI thread. */
    private fun savedQuery(c: Context, t: DiscTitle) = c.getSharedPreferences("subs", 0).getString("q#" + prefKey(t), null)

    /** Lets the viewer change the words searched (exact English name, season, episode…). */
    private fun editQuery(a: Activity, q: String, lang: String, t: DiscTitle, video: File?, done: (File) -> Unit) {
        val input = android.widget.EditText(a).apply { setSingleLine(true); setText(q); setSelection(q.length) }
        AlertDialog.Builder(a, R.style.DialogTheme)
            .setTitle(L.s("كلمات البحث", "Search words"))
            .setMessage(L.s("اكتب اسم الفيلم بالإنجليزي. للمسلسل أضف رقم الحلقة، مثل: dragon ball gt 5", "Type the English movie name. For a series add the episode, e.g. dragon ball gt 5"))
            .setView(input)
            .setPositiveButton(L.s("بحث", "Search")) { _, _ ->
                val nq = input.text.toString().trim()
                if (nq.isNotEmpty()) {
                    a.getSharedPreferences("subs", 0).edit().putString("q#" + prefKey(t), nq).apply()
                    pick(a, nq, lang, t, true, video, done)
                }
            }
            .setNegativeButton(L.s("إلغاء", "Cancel"), null).show()
    }

    fun pick(a: Activity, query: String, lang: String, t: DiscTitle, fromEdit: Boolean = false, video: File? = null, done: (File) -> Unit) {
        val q = (if (fromEdit) query else savedQuery(a, t) ?: query).trim()
        if (q.isEmpty() && video == null) { Toast.makeText(a, L.s("اكتب اسم الفيلم أولاً من الإعدادات", "Type the movie name in Settings first"), Toast.LENGTH_LONG).show(); return }
        val waiting = AlertDialog.Builder(a, R.style.DialogTheme)
            .setTitle(if (L.en) "Searching for ${if (lang == "ar") "Arabic" else "English"} subtitles…" else "جاري البحث عن ترجمة ${if (lang == "ar") "عربية" else "إنجليزية"}…")
            .setMessage(q).setNegativeButton(L.s("إلغاء", "Cancel"), null).show()
        thread(name = "SubsSearch") {
            val results = runCatching { search(a, q, lang, video) }.getOrDefault(emptyList())
            a.runOnUiThread {
                if (a.isFinishing || !waiting.isShowing) return@runOnUiThread
                waiting.dismiss()
                if (results.isEmpty()) {
                    AlertDialog.Builder(a, R.style.DialogTheme)
                        .setTitle(L.s("ما لقيت ترجمة لـ «$q»", "No subtitles for “$q”"))
                        .setMessage(L.s("جرّب كلمات ثانية: اسم الفيلم بالإنجليزي بالضبط، أو اسم أقصر.", "Try other words: the exact English name, or a shorter one."))
                        .setPositiveButton(L.s("✎  تعديل البحث", "✎  Edit search")) { _, _ -> editQuery(a, q, lang, t, video, done) }
                        .setNegativeButton(L.s("إلغاء", "Cancel"), null).show()
                    return@runOnUiThread
                }
                val labels = listOf(L.s("✎  تعديل البحث: «$q»", "✎  Edit search: “$q”")) + results.map { r ->
                    val tags = listOfNotNull(if (r.matched) L.s("✓ مطابقة لنسختك", "✓ matches your copy") else null,
                        r.episode.takeIf { it.isNotBlank() }, "⇩ ${r.downloads}", r.format.uppercase(),
                        if (r.machine) L.s("🤖 ترجمة آلية", "🤖 machine") else null).joinToString("  ·  ")
                    "${r.name}\n$tags"
                }
                AlertDialog.Builder(a, R.style.DialogTheme)
                    .setTitle(L.s("اختر الترجمة (${results.size})", "Choose subtitles (${results.size})"))
                    .setItems(labels.toTypedArray()) { _, i -> if (i == 0) editQuery(a, q, lang, t, video, done) else download(a, results[i - 1], lang, t, done) }
                    .setNegativeButton(L.s("إلغاء", "Cancel"), null).show()
            }
        }
    }

    private fun download(a: Activity, r: Result, lang: String, t: DiscTitle, done: (File) -> Unit) {
        Toast.makeText(a, L.s("جاري تحميل الترجمة…", "Downloading subtitles…"), Toast.LENGTH_SHORT).show()
        thread(name = "SubsDownload") {
            val f = runCatching { r.fetch()?.takeIf { it.size > 20 }?.let { store(a, it, r.format, lang) } }.getOrNull()
            a.runOnUiThread {
                if (f == null) { Toast.makeText(a, L.s("تعذّر تحميل الترجمة، جرّب غيرها", "Couldn't download the subtitles, try another one"), Toast.LENGTH_LONG).show(); return@runOnUiThread }
                remember(a, t, f)
                done(f)
            }
        }
    }
}
