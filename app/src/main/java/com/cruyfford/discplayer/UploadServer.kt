package com.cruyfford.discplayer

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import kotlin.concurrent.thread

/**
 * Wi-Fi upload: a small web server on the TV. Any computer or phone on the same network opens the address,
 * enters the code shown on the TV, picks a folder on the USB stick and drops files; they are written straight
 * to the stick at full quality.
 */
class UploadServer(private val c: Context, val code: String, private val events: Listener) : Thread("UploadServer") {

    interface Listener {
        fun started(name: String, size: Long, dir: String)
        fun progress(name: String, done: Long, size: Long)
        fun finished(name: String, ok: Boolean, error: String?)
    }

    private val socket: ServerSocket = (8090..8099).firstNotNullOfOrNull { p ->
        runCatching { ServerSocket(p, 16, InetAddress.getByName("0.0.0.0")) }.getOrNull()
    } ?: ServerSocket(0)
    val port: Int get() = socket.localPort

    init { isDaemon = true }

    override fun run() {
        while (!socket.isClosed) {
            val s = try { socket.accept() } catch (_: Exception) { break }
            thread(isDaemon = true, name = "UploadClient") { runCatching { handle(s) }.onFailure { DLog.add("upload: $it") }; runCatching { s.close() } }
        }
    }

    fun shutdown() = runCatching { socket.close() }

    // ------------------------------------------------------------------ places

    class Root(val name: String, val dir: File)

    fun roots(): List<Root> {
        val out = ArrayList<Root>()
        val seen = HashSet<String>()
        if (Build.VERSION.SDK_INT >= 24) runCatching {
            val sm = c.getSystemService(StorageManager::class.java)
            for (v in sm.storageVolumes) {
                if (!v.isRemovable) continue
                if (v.state != Environment.MEDIA_MOUNTED) continue
                val dir = if (Build.VERSION.SDK_INT >= 30) v.directory else runCatching { v.javaClass.getMethod("getPathFile").invoke(v) as File }.getOrNull()
                if (dir != null && seen.add(dir.absolutePath)) out += Root(v.getDescription(c) ?: dir.name, dir)
            }
        }
        File("/storage").listFiles()?.filter { it.isDirectory && it.name != "self" && it.name != "emulated" && it.canRead() }?.forEach {
            if (seen.add(it.absolutePath)) out += Root("USB ${it.name}", it)
        }
        val internal = Environment.getExternalStorageDirectory()
        if (seen.add(internal.absolutePath)) out += Root(L.s("ذاكرة التلفزيون", "TV storage"), internal)
        return out
    }

    /** [path] only if it is inside one of the roots (no escaping with ..). */
    private fun safeDir(path: String): File? {
        val f = runCatching { File(path).canonicalFile }.getOrNull() ?: return null
        return f.takeIf { d -> d.isDirectory && roots().any { r -> d.path == r.dir.canonicalPath || d.path.startsWith(r.dir.canonicalPath + "/") } }
    }

    private fun cleanName(n: String): String? =
        n.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").trim().trim('.').takeIf { it.isNotEmpty() && it != "." && it != ".." }?.take(200)

    // ------------------------------------------------------------------ HTTP

    private fun readLine(i: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = i.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > 16384) return null
        }
    }

    private fun send(o: OutputStream, status: String, type: String, body: ByteArray) {
        o.write("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
        o.write(body); o.flush()
    }

    private fun json(o: OutputStream, j: Any, status: String = "200 OK") = send(o, status, "application/json; charset=utf-8", j.toString().toByteArray())
    private fun error(o: OutputStream, status: String, msg: String) = json(o, JSONObject().put("error", msg), status)

    private fun handle(s: Socket) {
        s.soTimeout = 60_000
        s.receiveBufferSize = 1 shl 20
        val input = s.getInputStream().buffered(1 shl 16)
        val out = s.getOutputStream()
        val request = readLine(input) ?: return
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: return
            if (line.isEmpty()) break
            val k = line.substringBefore(':').trim().lowercase()
            headers[k] = line.substringAfter(':').trim()
        }
        val method = request.substringBefore(' ')
        val target = request.substringAfter(' ').substringBefore(' ')
        val path = target.substringBefore('?')
        val q = target.substringAfter('?', "").split('&').filter { it.contains('=') }
            .associate { URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8") }

        if (method == "GET" && (path == "/" || path == "/index.html")) {
            send(out, "200 OK", "text/html; charset=utf-8", c.assets.open("upload.html").use { it.readBytes() }); return
        }
        if (!path.startsWith("/api/")) { send(out, "404 Not Found", "text/plain", "Not found".toByteArray()); return }
        if (headers["x-code"] != code) { error(out, "403 Forbidden", "code"); return }

        when (path) {
            "/api/dirs" -> {
                val p = q["path"].orEmpty()
                if (p.isEmpty()) {
                    val arr = JSONArray()
                    roots().forEach { r ->
                        val st = runCatching { StatFs(r.dir.path) }.getOrNull()
                        arr.put(JSONObject().put("name", r.name).put("path", r.dir.absolutePath)
                            .put("free", st?.availableBytes ?: 0).put("total", st?.totalBytes ?: 0))
                    }
                    json(out, JSONObject().put("roots", arr)); return
                }
                val d = safeDir(p) ?: run { error(out, "404 Not Found", "folder"); return }
                val dirs = JSONArray(); val files = JSONArray()
                d.listFiles()?.filter { !it.isHidden }?.sortedBy { it.name.lowercase() }?.forEach { f ->
                    if (f.isDirectory) dirs.put(f.name) else files.put(JSONObject().put("name", f.name).put("size", f.length()))
                }
                val root = roots().firstOrNull { d.path.startsWith(it.dir.canonicalPath) }
                val st = runCatching { StatFs(d.path) }.getOrNull()
                json(out, JSONObject().put("path", d.absolutePath).put("root", root?.dir?.absolutePath ?: "")
                    .put("parent", if (root != null && d.path != root.dir.canonicalPath) d.parent else "")
                    .put("dirs", dirs).put("files", files).put("free", st?.availableBytes ?: 0))
            }
            "/api/mkdir" -> {
                val d = safeDir(q["path"].orEmpty()) ?: run { error(out, "404 Not Found", "folder"); return }
                val n = cleanName(q["name"].orEmpty()) ?: run { error(out, "400 Bad Request", "name"); return }
                val nd = File(d, n)
                if (nd.isDirectory || nd.mkdirs()) json(out, JSONObject().put("path", nd.absolutePath))
                else error(out, "500 Internal Server Error", L.s("ما قدرت أسوي المجلد. فعّل «السماح بكل الملفات» في البرنامج.", "Couldn't create the folder. Allow all-files access in the app."))
            }
            "/api/upload" -> {
                if (method != "PUT" && method != "POST") { error(out, "405 Method Not Allowed", "method"); return }
                val d = safeDir(q["path"].orEmpty()) ?: run { error(out, "404 Not Found", "folder"); return }
                val n = cleanName(q["name"].orEmpty()) ?: run { error(out, "400 Bad Request", "name"); return }
                val size = headers["content-length"]?.toLongOrNull() ?: run { error(out, "411 Length Required", "length"); return }
                val st = runCatching { StatFs(d.path) }.getOrNull()
                if (st != null && st.availableBytes < size) { error(out, "507 Insufficient Storage", L.s("ما فيه مساحة كافية في الفلاشة", "Not enough space on the USB stick")); return }
                val dest = File(d, n)
                val part = File(d, ".$n.part")
                events.started(n, size, d.absolutePath)
                var done = 0L
                val ok = runCatching {
                    part.outputStream().buffered(1 shl 20).use { w ->
                        val buf = ByteArray(1 shl 20)
                        var last = 0L
                        while (done < size) {
                            val r = input.read(buf, 0, minOf(buf.size.toLong(), size - done).toInt())
                            if (r < 0) throw java.io.EOFException("connection closed")
                            w.write(buf, 0, r); done += r
                            if (done - last > (4 shl 20) || done == size) { last = done; events.progress(n, done, size) }
                        }
                    }
                    if (dest.exists()) dest.delete()
                    if (!part.renameTo(dest)) { part.copyTo(dest, true); part.delete() }
                }
                if (ok.isSuccess) {
                    events.finished(n, true, null)
                    json(out, JSONObject().put("ok", true).put("path", dest.absolutePath))
                } else {
                    part.delete()
                    val e = ok.exceptionOrNull()
                    val msg = if (size >= 4L * 1024 * 1024 * 1024 && e !is java.io.EOFException)
                        L.s("تعذّرت الكتابة. إذا الفلاشة FAT32 فما تقبل ملف أكبر من 4GB: حوّلها لـ exFAT.", "Write failed. A FAT32 stick can't hold files over 4 GB: format it as exFAT.")
                    else L.s("تعذّرت الكتابة على الفلاشة: ${e?.message}", "Couldn't write to the USB stick: ${e?.message}")
                    events.finished(n, false, msg)
                    runCatching { error(out, "500 Internal Server Error", msg) }
                }
            }
            "/api/hello" -> json(out, JSONObject().put("ok", true).put("device", Build.MODEL))
            else -> error(out, "404 Not Found", "api")
        }
    }

    companion object {
        /** The TV's address on the home network (Wi-Fi or Ethernet). */
        fun address(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("eth")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        }.getOrNull()
    }
}
