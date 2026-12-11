package com.cruyfford.discplayer

import android.util.Base64
import java.security.MessageDigest

/** Audio CD names and cover from MusicBrainz + Cover Art Archive (free, no key). */
object MusicBrainz {
    class Album(val releaseId: String, val title: String, val artist: String, val year: String, val tracks: List<String>, val coverUrl: String)

    /** MusicBrainz disc ID from the TOC (track, control, LBA); track 0xAA = lead-out. */
    fun discId(toc: List<Triple<Int, Int, Long>>): String? {
        val tracks = toc.filter { it.first in 1..99 }.sortedBy { it.first }
        if (tracks.isEmpty()) return null
        var leadOut = toc.firstOrNull { it.first == 0xAA }?.third ?: return null
        var last = tracks.last()
        // Enhanced CD: a data track after the audio session. MusicBrainz ends the disc before it.
        if (last.second and 4 != 0 && tracks.size > 1) {
            leadOut = last.third - 11400
            last = tracks.dropLast(1).last()
        }
        val first = tracks.first().first
        val offsets = LongArray(100)
        offsets[0] = leadOut + 150
        tracks.filter { it.first <= last.first }.forEach { offsets[it.first] = it.third + 150 }
        val sb = StringBuilder()
        sb.append("%02X".f(first)).append("%02X".f(last.first))
        for (i in 0 until 100) sb.append("%08X".f(offsets[i]))
        val sha = MessageDigest.getInstance("SHA-1").digest(sb.toString().toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(sha, Base64.NO_WRAP).replace('+', '.').replace('/', '_').replace('=', '-')
    }

    fun lookup(toc: List<Triple<Int, Int, Long>>): Album? {
        val id = discId(toc) ?: return null
        DLog.add("musicbrainz disc id $id")
        val js = Net.json("https://musicbrainz.org/ws/2/discid/$id?inc=recordings+artist-credits&fmt=json",
            mapOf("Accept" to "application/json")) ?: return null
        val releases = js.optJSONArray("releases") ?: return null
        for (i in 0 until releases.length()) {
            val r = releases.optJSONObject(i) ?: continue
            val media = r.optJSONArray("media") ?: continue
            for (m in 0 until media.length()) {
                val med = media.optJSONObject(m) ?: continue
                val discs = med.optJSONArray("discs")
                val hasDisc = discs != null && (0 until discs.length()).any { discs.optJSONObject(it)?.optString("id") == id }
                if (!hasDisc && releases.length() > 1) continue
                val tr = med.optJSONArray("tracks") ?: continue
                val names = (0 until tr.length()).map { tr.optJSONObject(it)?.optString("title").orEmpty() }
                val credit = r.optJSONArray("artist-credit")
                val artist = if (credit == null) "" else (0 until credit.length()).joinToString("") {
                    val o = credit.optJSONObject(it); (o?.optString("name") ?: "") + (o?.optString("joinphrase") ?: "")
                }
                val rid = r.optString("id")
                val cover = if (r.optJSONObject("cover-art-archive")?.optBoolean("front", true) != false)
                    "https://coverartarchive.org/release/$rid/front-500" else ""
                return Album(rid, r.optString("title"), artist, r.optString("date").take(4), names, cover)
            }
        }
        return null
    }
}
