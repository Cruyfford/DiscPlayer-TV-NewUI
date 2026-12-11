package com.cruyfford.discplayer

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Discs played on this TV: name, artwork and how far they were watched ("شوهد مؤخراً"). */
object Library {
    data class Entry(
        val label: String,
        val title: String,
        val kind: String,
        val posterUrl: String,
        val lastPlayed: Long,
        val progress: Float,
    )

    private const val MAX = 40

    fun list(c: Context): List<Entry> {
        val raw = c.getSharedPreferences("library", 0).getString("items", "[]") ?: "[]"
        val arr = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { o ->
                Entry(o.optString("label"), o.optString("title"), o.optString("kind"), o.optString("poster"),
                    o.optLong("time"), o.optDouble("progress", 0.0).toFloat())
            }
        }.filter { it.label.isNotBlank() }.sortedByDescending { it.lastPlayed }
    }

    private fun save(c: Context, items: List<Entry>) {
        val arr = JSONArray()
        items.sortedByDescending { it.lastPlayed }.take(MAX).forEach { e ->
            arr.put(JSONObject().put("label", e.label).put("title", e.title).put("kind", e.kind)
                .put("poster", e.posterUrl).put("time", e.lastPlayed).put("progress", e.progress.toDouble()))
        }
        c.getSharedPreferences("library", 0).edit().putString("items", arr.toString()).apply()
    }

    @Synchronized
    fun update(c: Context, label: String, title: String? = null, kind: String? = null, posterUrl: String? = null, progress: Float? = null) {
        if (label.isBlank()) return
        val items = list(c).toMutableList()
        val old = items.firstOrNull { it.label == label }
        items.removeAll { it.label == label }
        items += Entry(
            label,
            title?.takeIf { it.isNotBlank() } ?: old?.title ?: label.replace('_', ' '),
            kind ?: old?.kind ?: "",
            posterUrl?.takeIf { it.isNotBlank() } ?: old?.posterUrl ?: "",
            System.currentTimeMillis(),
            progress ?: old?.progress ?: 0f,
        )
        save(c, items)
    }

    @Synchronized
    fun remove(c: Context, label: String) = save(c, list(c).filter { it.label != label })
}
