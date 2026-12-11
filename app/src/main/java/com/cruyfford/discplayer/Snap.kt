package com.cruyfford.discplayer

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import java.io.File

/**
 * Screenshots for the CI emulator: draws the activity's own window into a PNG
 * (adb screencap misses windows over a video surface). Started with --es snap NAME [--el snap_ms N].
 */
object Snap {
    fun schedule(a: Activity) {
        val name = a.intent.getStringExtra("snap") ?: return
        val delay = a.intent.getLongExtra("snap_ms", 8000)
        Handler(Looper.getMainLooper()).postDelayed({ save(a, name) }, delay)
    }

    fun save(a: Activity, name: String) {
        runCatching {
            val v = a.window.decorView
            if (v.width <= 0 || v.height <= 0) return
            val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
            v.draw(Canvas(b))
            // Public Pictures (needs the all-files permission the CI grants); else the app's own folder.
            val pub = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES), "DiscPlayerSnaps")
            val dir = if (pub.mkdirs() || pub.isDirectory) pub else File(a.getExternalFilesDir(null), "snaps").apply { mkdirs() }
            File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
            DLog.add("snap saved: $name")
        }.onFailure { DLog.add("snap failed: $it") }
    }
}
