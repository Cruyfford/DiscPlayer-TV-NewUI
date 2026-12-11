package com.cruyfford.discplayer

import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Tiny local HTTP server: serves each title's decrypted VOB set as one seekable
 * MPEG-PS stream, so VLC can play it with full seeking support.
 */
class DiscServer : Thread("DiscServer") {
    private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = socket.localPort

    init { isDaemon = true }

    fun urlFor(t: DiscTitle) = "http://127.0.0.1:$port/t/${t.id}.${t.extension}"

    override fun run() {
        while (!socket.isClosed) {
            val c = try { socket.accept() } catch (_: Exception) { break }
            thread(isDaemon = true, name = "DiscClient") { runCatching { handle(c) }; runCatching { c.close() } }
        }
    }

    fun shutdown() = runCatching { socket.close() }

    private fun handle(c: Socket) {
        c.soTimeout = 30000
        val input = c.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val request = input.readLine() ?: return
        var range: String? = null
        while (true) {
            val line = input.readLine() ?: break
            if (line.isEmpty()) break
            if (line.startsWith("Range:", true)) range = line.substringAfter(':').trim()
        }
        val parts = request.split(' ')
        val method = parts.getOrNull(0) ?: return
        val path = parts.getOrNull(1) ?: return
        val out = BufferedOutputStream(c.getOutputStream(), 256 * 1024)

        val id = Regex("/t/(\\d+)\\.[a-z0-9]+").matchEntire(path)?.groupValues?.get(1)?.toIntOrNull()
        val title = DiscSession.titles.firstOrNull { it.id == id }
        if (title == null) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush(); return
        }

        val size = title.sizeBytes
        var start = 0L
        var end = size - 1
        if (range != null && range.startsWith("bytes=")) {
            val spec = range.removePrefix("bytes=").substringBefore(',')
            val a = spec.substringBefore('-').trim()
            val b = spec.substringAfter('-').trim()
            if (a.isNotEmpty()) {
                start = a.toLong()
                if (b.isNotEmpty()) end = minOf(b.toLong(), size - 1)
            } else if (b.isNotEmpty()) {
                start = maxOf(0, size - b.toLong())
            }
        }
        if (start < 0 || start >= size || end < start) {
            out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$size\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush(); return
        }
        val header = StringBuilder()
        header.append(if (range != null) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        header.append("Content-Type: ${if (title.audioCd) "audio/wav" else if (title.isFile) "application/octet-stream" else "video/mpeg"}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
        header.append("Content-Length: ${end - start + 1}\r\n")
        if (range != null) header.append("Content-Range: bytes $start-$end/$size\r\n")
        header.append("\r\n")
        out.write(header.toString().toByteArray())
        if (method.equals("HEAD", true)) { out.flush(); return }

        DLog.add("serve #${title.id} (VTS ${title.vts} PGC ${title.pgc}): bytes $start-$end")
        val unit = title.sectorBytes
        val buf = ByteArray(32 * unit)
        var pos = start
        val prefix = if (title.audioCd) 44 else 0
        if (title.audioCd && pos < 44) {
            val h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()).putInt((size - 8).toInt()).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1.toShort()).putShort(2.toShort()).putInt(44100).putInt(176400).putShort(4.toShort()).putShort(16.toShort()).put("data".toByteArray()).putInt((size - 44).toInt())
            val n = minOf(end + 1 - pos, 44 - pos).toInt()
            out.write(h.array(), pos.toInt(), n); pos += n
        }
        while (pos <= end) {
            if (DiscSession.titles.none { it === title }) break
            val sector = (pos - prefix) / unit
            val within = ((pos - prefix) % unit).toInt()
            val (lba, leftInExtent) = locate(title, sector) ?: break
            val needed = (end - prefix - sector * unit) / unit + 1
            val n = minOf(if (title.audioCd) 16L else 32L, leftInExtent, needed).toInt()
            val t0 = System.currentTimeMillis()
            val got = when {
                title.audioCd -> DiscSession.scsi?.readAudio(lba, n, buf) ?: -1
                title.isFile -> DiscSession.scsi?.readData(lba, n, buf) ?: -1
                else -> DiscSession.read(lba, n, buf, title.keyStart)
            }
            DLog.lastReadMs = System.currentTimeMillis() - t0
            if (DLog.lastReadMs > 3000) DLog.add("slow read at $lba: ${DLog.lastReadMs} ms")
            if (got <= 0) { DLog.add("read failed at $lba: ${DvdNative.nativeError()}"); break }
            val bytes = minOf(got * unit.toLong() - within, end + 1 - pos).toInt()
            // Region mismatch: the drive will refuse every protected sector, stop at once. Region OK: a scratch
            // or a weak spot on the disc; skip past it and only give up if the drive keeps failing.
            val skips = DiscSession.scsi?.consecutiveSkips ?: 0
            if (!title.isFile && DLog.bytesServed < 16L * 1024 * 1024 && skips >= (if (DiscSession.regionProblem) 1 else 6)) {
                DLog.add("drive refuses protected sectors at $lba, stopping")
                DiscSession.playError = DiscSession.refusalReason()
                break
            }
            out.write(buf, within, bytes)
            DLog.bytesServed += bytes
            pos += bytes
        }
        out.flush()
    }

    /** Maps a sector index inside the title to (disc LBA, sectors left in that extent). */
    private fun locate(t: DiscTitle, sector: Long): Pair<Long, Long>? {
        var s = sector
        for (e in t.extents) {
            if (s < e.sectors) return (e.lba + s) to (e.sectors - s)
            s -= e.sectors
        }
        return null
    }
}
