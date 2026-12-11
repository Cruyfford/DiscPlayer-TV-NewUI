package com.cruyfford.discplayer

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import androidx.annotation.RequiresApi

/**
 * Exposes the inserted DVD as a decrypted, seekable disc image file (Android 8+), so VLC's
 * DVD engine (dvdnav) can play it with the real disc menus. Reads go through [DiscSession.readImage].
 */
object DiscImage {
    private var pfd: ParcelFileDescriptor? = null
    private var thread: HandlerThread? = null
    private var path: String? = null
    @Volatile private var reads = 0

    /** The open image as a file descriptor (VLC "fd://" + dvdnav demuxer). */
    val fileDescriptor: java.io.FileDescriptor? get() = pfd?.fileDescriptor

    val supported: Boolean get() = Build.VERSION.SDK_INT >= 26

    /** Returns a path VLC can open ("dvd://" + path), or null. */
    fun open(c: Context): String? {
        if (!supported) return null
        if (pfd != null && path != null) return path
        close()
        if (DiscSession.volumeSectors <= 0 || DiscSession.keyRanges.isEmpty()) return null
        return runCatching { open26(c) }.onFailure { DLog.add("disc image: $it") }.getOrNull()
    }

    @RequiresApi(26)
    private fun open26(c: Context): String {
        val total = DiscSession.volumeSectors * 2048L
        val ht = HandlerThread("DiscImage").also { it.start() }
        thread = ht
        val sm = c.getSystemService(StorageManager::class.java)
        val cb = object : ProxyFileDescriptorCallback() {
            private val cache = ByteArray(32 * 2048)
            private var cacheLba = -1L
            private var cacheCount = 0

            override fun onGetSize(): Long = total

            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                if (reads++ < 3) DLog.add("disc image: VLC reads $size bytes at sector ${offset / 2048}")
                var done = 0
                while (done < size) {
                    val pos = offset + done
                    if (pos >= total) break
                    val lba = pos / 2048
                    if (lba < cacheLba || lba >= cacheLba + cacheCount) {
                        val n = minOf(32L, DiscSession.volumeSectors - lba).toInt()
                        val got = DiscSession.readImage(lba, n, cache)
                        if (got <= 0) {
                            DLog.add("disc image: read failed at $lba")
                            if (done > 0) break
                            throw ErrnoException("onRead", OsConstants.EIO)
                        }
                        cacheLba = lba; cacheCount = got
                    }
                    val within = (pos - cacheLba * 2048).toInt()
                    val n = minOf((size - done).toLong(), (cacheCount * 2048 - within).toLong(), total - pos).toInt()
                    if (n <= 0) break
                    System.arraycopy(cache, within, data, done, n)
                    done += n
                }
                return done
            }

            override fun onRelease() {
                ht.quitSafely()
            }
        }
        val fd = sm.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, cb, Handler(ht.looper))
        pfd = fd
        reads = 0
        path = "/proc/self/fd/${fd.fd}"
        DLog.add("disc image: ${DiscSession.volumeSectors} sectors, ${DiscSession.keyRanges.size} VOB files, fd ${fd.fd}")
        return "/proc/self/fd/${fd.fd}"
    }

    fun close() {
        runCatching { pfd?.close() }
        pfd = null
        path = null
        thread = null
    }
}
