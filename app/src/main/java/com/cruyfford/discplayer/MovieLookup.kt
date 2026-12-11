package com.cruyfford.discplayer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class MovieInfo(
    val title: String,
    val arabicTitle: String = "",
    val year: String,
    val genre: String,
    val plot: String,
    val posterUrl: String,
    val backdropUrl: String = "",
    /** English summary, for the English interface. */
    val englishPlot: String = "",
)

/** Finds the film's poster and details online from the disc name (iTunes Search API, no key needed). */
object MovieLookup {
    private val generic = setOf("DVD", "DVDVIDEO", "DVD VIDEO", "VIDEO", "DISC", "MOVIE", "VOLUME", "UNTITLED", "NO NAME")
    private val noise = Regex(
        "\\b(DISC|DISK|D|CD|DVD|PAL|NTSC|WS|FS|SE|CE|UE|R[0-9]|REGION|WIDESCREEN|FULLSCREEN|SPECIAL|EDITION|" +
            "COLLECTORS|ULTIMATE|DELUXE|EXTENDED|UNRATED|DIRECTORS|CUT|SIDE|UK|US|USA|EU|FR|DE|IT|ES|GER|ARA|ENG|DVD9|DVD5)\\b"
    )

    /** Turns a volume label like "THE_LION_KING_D1_WS" into "the lion king". */
    fun cleanLabel(label: String): String? {
        var s = label.uppercase().replace('_', ' ').replace('.', ' ').replace('-', ' ')
        s = s.replace(Regex("([A-Z])([0-9])"), "$1 $2")
        s = noise.replace(s, " ")
        s = s.replace(Regex("\\b[0-9]\\b"), " ").replace(Regex("\\s+"), " ").trim()
        if (s.length < 2 || s in generic) return null
        return s.lowercase()
    }

    fun savedName(c: Context, label: String): String? =
        c.getSharedPreferences("names", 0).getString(label, null)

    fun saveName(c: Context, label: String, name: String) =
        c.getSharedPreferences("names", 0).edit().putString(label, name).apply()

    /** iTunes first (sharp posters), then Wikipedia; Arabic title and summary from Arabic Wikipedia when available. */
    fun search(query: String, tmdbKey: String = ""): MovieInfo? {
        if (tmdbKey.isNotBlank()) runCatching { tmdb(query, tmdbKey) }.getOrNull()?.let { return it }
        val ti = runCatching { itunes(query) }.getOrNull()
        val wiki = runCatching { wikipedia(query) }.getOrNull()
        if (ti == null) return wiki
        if (wiki == null) return ti
        return ti.copy(
            arabicTitle = wiki.arabicTitle,
            englishPlot = ti.englishPlot.ifBlank { wiki.englishPlot },
            plot = if (wiki.plot.any { c -> c in '\u0600'..'\u06FF' } || ti.plot.isBlank()) wiki.plot else ti.plot,
        )
    }

    private fun tmdb(query: String, key: String): MovieInfo? {
        val q = URLEncoder.encode(query, "UTF-8")
        val k = URLEncoder.encode(key, "UTF-8")
        val url = "https://api.themoviedb.org/3/search/movie?api_key=$k&query=$q"
        val r = getJson(url)?.optJSONArray("results")?.optJSONObject(0) ?: return null
        val id = r.optLong("id")
        val ar = if (id > 0) getJson("https://api.themoviedb.org/3/movie/$id?api_key=$k&language=ar") else null
        fun image(path: String, size: String) = if (path.startsWith("/")) "https://image.tmdb.org/t/p/$size$path" else ""
        return MovieInfo(title = r.optString("title", query), arabicTitle = ar?.optString("title") ?: "",
            year = r.optString("release_date").take(4), genre = ar?.optJSONArray("genres")?.optJSONObject(0)?.optString("name") ?: "",
            plot = ar?.optString("overview")?.takeIf { it.isNotBlank() } ?: r.optString("overview"),
            englishPlot = r.optString("overview"),
            posterUrl = image(r.optString("poster_path"), "w780"), backdropUrl = image(r.optString("backdrop_path"), "w1280"))
    }

    private fun wikipedia(query: String): MovieInfo? {
        val q = URLEncoder.encode("$query film", "UTF-8")
        val js = getJson("https://en.wikipedia.org/w/api.php?action=query&format=json&formatversion=2&generator=search" +
            "&gsrsearch=$q&gsrlimit=1&prop=pageimages%7Cextracts%7Cdescription%7Clanglinks&piprop=thumbnail&pithumbsize=600" +
            "&pilicense=any&exintro=1&explaintext=1&exsentences=4&lllang=ar") ?: return null
        val page = js.optJSONObject("query")?.optJSONArray("pages")?.optJSONObject(0)
        if (page == null) { DLog.add("wiki: no match for '$query'"); return null }
        val title = page.optString("title").replace(Regex(" \\(.*film\\)$"), "")
        val desc = page.optString("description")
        val year = Regex("(19|20)\\d\\d").find(desc)?.value ?: ""
        var plot = page.optString("extract")
        val englishPlot = plot
        var arTitle = ""
        page.optJSONArray("langlinks")?.optJSONObject(0)?.optString("title")?.takeIf { it.isNotBlank() }?.let { ar ->
            arTitle = ar.replace(Regex(" \\(.*\\)$"), "")
            val t = URLEncoder.encode(ar, "UTF-8")
            getJson("https://ar.wikipedia.org/w/api.php?action=query&format=json&formatversion=2&prop=extracts" +
                "&exintro=1&explaintext=1&exsentences=4&titles=$t")
                ?.optJSONObject("query")?.optJSONArray("pages")?.optJSONObject(0)?.optString("extract")
                ?.takeIf { it.isNotBlank() }?.let { plot = it }
        }
        return MovieInfo(
            title = title,
            arabicTitle = arTitle,
            year = year,
            genre = "",
            plot = plot,
            englishPlot = englishPlot,
            posterUrl = page.optJSONObject("thumbnail")?.optString("source") ?: "",
        )
    }

    private fun itunes(query: String): MovieInfo? {
        val q = URLEncoder.encode(query, "UTF-8")
        val js = getJson("https://itunes.apple.com/search?term=$q&media=movie&limit=1") ?: return null
        val r = js.optJSONArray("results")?.optJSONObject(0)
        if (r == null) { DLog.add("itunes: no match for '$query'"); return null }
        var plot = r.optString("longDescription", r.optString("shortDescription", ""))
        val englishPlot = plot
        // Prefer an Arabic description when the Saudi store has one.
        val id = r.optLong("trackId", 0)
        if (id != 0L) {
            getJson("https://itunes.apple.com/lookup?id=$id&country=sa&lang=ar_sa")
                ?.optJSONArray("results")?.optJSONObject(0)
                ?.optString("longDescription", "")
                ?.takeIf { d -> d.any { it in '؀'..'ۿ' } }
                ?.let { plot = it }
        }
        val art = r.optString("artworkUrl100", "")
        return MovieInfo(
            title = r.optString("trackName", query),
            year = r.optString("releaseDate", "").take(4),
            genre = r.optString("primaryGenreName", ""),
            plot = plot,
            englishPlot = englishPlot,
            posterUrl = art.replace(Regex("/\\d+x\\d+bb\\."), "/600x900bb."),
        )
    }

    /** Downloads the poster, keeping a copy so the next time it shows instantly. */
    fun poster(c: Context, url: String): Bitmap? {
        if (url.isBlank()) return null
        val f = File(c.cacheDir, "poster_${url.hashCode()}.jpg")
        if (!f.exists()) {
            val bytes = getBytes(url) ?: return null
            f.writeBytes(bytes)
        }
        return BitmapFactory.decodeFile(f.absolutePath)
    }

    /** The poster only if it was downloaded before (no network: safe on the UI thread). */
    fun cachedPoster(c: Context, url: String): Bitmap? {
        if (url.isBlank()) return null
        val f = File(c.cacheDir, "poster_${url.hashCode()}.jpg")
        return if (f.exists()) BitmapFactory.decodeFile(f.absolutePath) else null
    }

    private fun getJson(url: String): JSONObject? =
        getBytes(url)?.let { runCatching { JSONObject(String(it, Charsets.UTF_8)) }.getOrNull() }

    private fun getBytes(url: String): ByteArray? = try {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 10000
        conn.setRequestProperty("User-Agent", "DiscPlayer-TV")
        try {
            val code = conn.responseCode
            if (code != 200) { DLog.add("net $code: ${URL(url).host}"); null } else conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    } catch (e: Exception) {
        DLog.add("net error: $e")
        null
    }
}
