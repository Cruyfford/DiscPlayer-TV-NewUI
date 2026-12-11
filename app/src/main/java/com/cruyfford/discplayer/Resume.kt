package com.cruyfford.discplayer

import android.content.Context

/** Remembers where each title of each disc was stopped. */
object Resume {
    fun key(t: DiscTitle) = if (t.fileName.startsWith("/")) "file#${t.fileName}" else "${DiscSession.label}#${t.vts}.${t.pgc}.${t.extents.first().lba}"

    /** Saved position of a film on a USB stick. */
    fun getFile(c: Context, f: java.io.File): Long = c.getSharedPreferences("resume", 0).getLong("file#${f.absolutePath}", 0)

    fun get(c: Context, t: DiscTitle): Long = c.getSharedPreferences("resume", 0).getLong(key(t), 0)

    fun save(c: Context, t: DiscTitle, posMs: Long, lenMs: Long) {
        val p = c.getSharedPreferences("resume", 0).edit()
        if (posMs > 60_000 && (lenMs <= 0 || posMs < lenMs - 120_000)) p.putLong(key(t), posMs) else p.remove(key(t))
        p.apply()
    }
}
