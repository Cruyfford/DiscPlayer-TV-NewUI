package com.cruyfford.discplayer

/** Read-only ISO 9660/Joliet media scan. UDF-only and raw Mode 2 XA are not implemented. */
object MediaDisc {
    data class Scan(val kind: String, val label: String, val titles: List<DiscTitle>)
    private val supported = setOf("mp4","m4v","mkv","avi","mov","mpg","mpeg","vob","ts","m2ts","webm","wmv","mp3","flac","wav","aac","m4a","ogg","opus","wma","ac3")
    private fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 255) or ((b[o+1].toInt() and 255) shl 8)
    private fun u32(b: ByteArray, o: Int): Long = (0..3).fold(0L) { v, i -> v or ((b[o+i].toLong() and 255) shl (8*i)) }
    fun scan(drive: UsbScsi): Scan? {
        fun block(lba: Long): ByteArray {
            val b = ByteArray(2048)
            if (drive.readData(lba, 1, b) != 1) throw java.io.IOException("sector read failed")
            return b
        }
        var primary: ByteArray? = null
        var joliet: ByteArray? = null
        for (lba in 16L..31L) {
            val b = block(lba)
            if (String(b, 1, 5, Charsets.US_ASCII) != "CD001") continue
            when (b[0].toInt() and 255) {
                1 -> primary = b
                2 -> if (b[88] == 0x25.toByte() && b[89] == 0x2F.toByte()) joliet = b
                255 -> break
            }
        }
        val p = primary ?: return null
        val v = joliet ?: p
        val charset = if (joliet != null) Charsets.UTF_16BE else Charsets.ISO_8859_1
        if (u16(v, 128) != 2048) return null
        val label = String(v, 40, 32, charset).trim().ifBlank { "Media disc" }
        val found = ArrayList<DiscTitle>()
        val visited = HashSet<Long>()
        var dvd = false
        var bd = false
        var dirs = 0
        fun walk(lba: Long, bytes: Long, prefix: String, depth: Int) {
            if (depth > 12 || dirs++ > 256 || !visited.add(lba) || bytes <= 0 || bytes > 4L*1024*1024) return
            for (s in 0 until (bytes+2047)/2048) {
                val b = block(lba+s)
                var o = 0
                while (o+34 <= b.size) {
                    val n = b[o].toInt() and 255
                    if (n < 34 || o+n > b.size) break
                    val nl = b[o+32].toInt() and 255
                    val flags = b[o+25].toInt() and 255
                    if (nl > 0 && 33+nl <= n && !(nl == 1 && b[o+33].toInt() in 0..1)) {
                        val name = String(b,o+33,nl,charset).substringBefore(';').trimEnd('.')
                        val start = u32(b,o+2) + (b[o+1].toInt() and 255)
                        val size = u32(b,o+10)
                        if (flags and 2 != 0) {
                            if (depth == 0 && name.equals("VIDEO_TS",true)) dvd = true
                            else { if (depth == 0 && name.equals("BDMV",true)) bd = true; walk(start,size,prefix+name+"/",depth+1) }
                        } else if (flags and 128 == 0 && size > 0 && found.size < 500 && name.substringAfterLast('.',"").lowercase() in supported && b[o+26].toInt()==0 && b[o+27].toInt()==0) {
                            found.add(DiscTitle(0,listOf(Extent(start,(size+2047)/2048)),0,emptyList(),emptyList(),fileName=prefix+name,exactBytes=size))
                        }
                    }
                    o+=n
                }
            }
        }
        walk(u32(v,158)+(v[157].toInt() and 255),u32(v,166),"",0)
        if (dvd) return Scan("DVD-Video",label,emptyList())
        return Scan(if (bd) "BDMV (ISO bridge)" else "Media disc",label,found.sortedBy { it.fileName.lowercase() })
    }
}
