package com.cruyfford.discplayer

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Small HTTP helper used by the online lookups (subtitles, MusicBrainz, cover art). */
object Net {
    const val UA = "DiscPlayerTV/1.1 ( https://github.com/Cruyfford/DiscPlayer-TV-Premium )"

    fun get(url: String, headers: Map<String, String> = emptyMap()): ByteArray? = request("GET", url, headers, null)

    fun post(url: String, body: String, headers: Map<String, String> = emptyMap()): ByteArray? =
        request("POST", url, headers + ("Content-Type" to "application/json"), body.toByteArray())

    fun json(url: String, headers: Map<String, String> = emptyMap()): JSONObject? =
        get(url, headers)?.let { runCatching { JSONObject(String(it, Charsets.UTF_8)) }.getOrNull() }

    fun jsonArray(url: String, headers: Map<String, String> = emptyMap()): JSONArray? =
        get(url, headers)?.let { runCatching { JSONArray(String(it, Charsets.UTF_8)) }.getOrNull() }

    private fun request(method: String, url: String, headers: Map<String, String>, body: ByteArray?): ByteArray? {
        var target = url
        repeat(5) {
            val conn = try { URL(target).openConnection() as HttpURLConnection } catch (e: Exception) { DLog.add("net: $e"); return null }
            try {
                conn.requestMethod = method
                conn.connectTimeout = 10000
                conn.readTimeout = 20000
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", headers["User-Agent"] ?: UA)
                conn.setRequestProperty("Accept", headers["Accept"] ?: "*/*")
                headers.forEach { (k, v) -> if (k != "User-Agent" && k != "Accept") conn.setRequestProperty(k, v) }
                if (body != null) {
                    conn.doOutput = true
                    conn.outputStream.use { it.write(body) }
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: return null
                    target = URL(URL(target), loc).toString()
                    return@repeat
                }
                if (code !in 200..299) {
                    DLog.add("net $code: ${URL(target).host}")
                    return null
                }
                return conn.inputStream.use { it.readBytes() }
            } catch (e: Exception) {
                DLog.add("net error: $e")
                return null
            } finally {
                conn.disconnect()
            }
        }
        return null
    }
}
