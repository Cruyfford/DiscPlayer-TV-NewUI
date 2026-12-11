package com.cruyfford.discplayer

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** In-app log shown on the diagnostics screens (no adb needed). */
object DLog {
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile var bytesServed = 0L
    @Volatile var readErrors = 0
    @Volatile var lastReadMs = 0L

    @JvmStatic
    fun add(s: String) {
        Log.i("DiscPlayer", s)
        synchronized(lines) {
            lines.addLast("${fmt.format(Date())}  $s")
            while (lines.size > 400) lines.removeFirst()
        }
    }

    /** Called from native code (libdvdcss messages). */
    @JvmStatic
    fun fromNative(s: String) = add("css: $s")

    fun tail(n: Int): List<String> = synchronized(lines) { lines.toList().takeLast(n) }
}
