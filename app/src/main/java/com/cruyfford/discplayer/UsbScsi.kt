package com.cruyfford.discplayer

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * USB Mass Storage Bulk-Only Transport + SCSI/MMC commands for an optical drive.
 * Android lets an app drive a USB device directly once the user grants permission.
 */
class UsbScsi private constructor(
    private val conn: UsbDeviceConnection,
    private val intf: UsbInterface,
    private val epIn: UsbEndpoint,
    private val epOut: UsbEndpoint,
) {
    var lun = 0
        private set
    var vendor = ""
        private set
    var product = ""
        private set

    private var tag = 1
    /** Sense key, ASC, ASCQ of the last failed command. */
    val sense = IntArray(3)

    companion object {
        const val DIR_NONE = 0
        const val DIR_IN = 1
        const val DIR_OUT = 2
        const val OK = 0
        const val CHECK = 1
        const val ERR = -1
        private const val TAG = "UsbScsi"
        private const val CHUNK = 16384
        private const val READ_BATCH = 32

        fun hasMassStorage(d: UsbDevice): Boolean =
            (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE }

        /** Opens [device] and returns a handle if it contains a CD/DVD drive. */
        fun open(manager: UsbManager, device: UsbDevice): UsbScsi? {
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                if (intf.interfaceClass != UsbConstants.USB_CLASS_MASS_STORAGE) continue
                if (intf.interfaceProtocol != 0x50) continue // Bulk-Only only
                var inEp: UsbEndpoint? = null
                var outEp: UsbEndpoint? = null
                for (e in 0 until intf.endpointCount) {
                    val ep = intf.getEndpoint(e)
                    if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                    if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep else outEp = ep
                }
                if (inEp == null || outEp == null) continue
                val conn = manager.openDevice(device) ?: continue
                if (!conn.claimInterface(intf, true)) { conn.close(); continue }
                val s = UsbScsi(conn, intf, inEp, outEp)
                if (s.selectOpticalLun()) return s
                conn.releaseInterface(intf)
                conn.close()
            }
            return null
        }
    }

    fun close() {
        try { conn.releaseInterface(intf) } catch (_: Exception) {}
        try { conn.close() } catch (_: Exception) {}
    }

    private fun selectOpticalLun(): Boolean {
        val b = ByteArray(1)
        val r = conn.controlTransfer(0xA1, 0xFE, 0, intf.id, b, 1, 1000)
        val maxLun = if (r == 1) (b[0].toInt() and 0x0F) else 0
        for (l in 0..maxLun) {
            lun = l
            val inq = ByteArray(36)
            var res = command(byteArrayOf(0x12, 0, 0, 0, 36, 0), inq, 0, 36, DIR_IN)
            if (res != OK) res = command(byteArrayOf(0x12, 0, 0, 0, 36, 0), inq, 0, 36, DIR_IN)
            if (res != OK) continue
            if ((inq[0].toInt() and 0x1F) == 0x05) {
                vendor = String(inq, 8, 8, Charsets.US_ASCII).trim()
                product = String(inq, 16, 16, Charsets.US_ASCII).trim()
                Log.i(TAG, "Optical drive on LUN $l: $vendor $product")
                return true
            }
        }
        return false
    }

    // ------------------------------------------------------------ transport

    @Synchronized
    fun command(cdb: ByteArray, data: ByteArray?, off: Int, len: Int, dir: Int, timeoutMs: Int = 30000): Int {
        val r = transport(cdb, data, off, len, dir, timeoutMs)
        if (r == CHECK) requestSense() else if (r == ERR) sense.fill(0)
        return r
    }

    private fun transport(cdb: ByteArray, data: ByteArray?, off: Int, len: Int, dir: Int, timeoutMs: Int): Int {
        val t = tag++
        val dataLen = if (dir == DIR_NONE || data == null) 0 else len
        val cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN)
        cbw.putInt(0x43425355)
        cbw.putInt(t)
        cbw.putInt(dataLen)
        cbw.put(if (dir == DIR_IN) 0x80.toByte() else 0)
        cbw.put(lun.toByte())
        cbw.put(cdb.size.coerceAtMost(16).toByte())
        cbw.put(cdb.copyOf(16))
        if (conn.bulkTransfer(epOut, cbw.array(), 31, 5000) != 31) {
            resetRecovery(); return ERR
        }
        if (dataLen > 0) {
            var done = 0
            while (done < dataLen) {
                val n = minOf(CHUNK, dataLen - done)
                val r = if (dir == DIR_IN) conn.bulkTransfer(epIn, data, off + done, n, timeoutMs)
                        else conn.bulkTransfer(epOut, data, off + done, n, timeoutMs)
                if (r < 0) { clearHalt(if (dir == DIR_IN) epIn else epOut); break }
                done += r
                if (r < n) break
            }
        }
        val csw = ByteArray(13)
        var r = conn.bulkTransfer(epIn, csw, 13, timeoutMs)
        if (r != 13) {
            clearHalt(epIn)
            r = conn.bulkTransfer(epIn, csw, 13, timeoutMs)
        }
        if (r != 13) { resetRecovery(); return ERR }
        val bb = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN)
        if (bb.getInt(0) != 0x53425355) { resetRecovery(); return ERR }
        return when (csw[12].toInt()) {
            0 -> OK
            1 -> CHECK
            else -> { resetRecovery(); ERR }
        }
    }

    private fun requestSense() {
        val buf = ByteArray(18)
        val r = transport(byteArrayOf(0x03, 0, 0, 0, 18, 0), buf, 0, 18, DIR_IN, 5000)
        if (r == OK) {
            sense[0] = buf[2].toInt() and 0x0F
            sense[1] = buf[12].toInt() and 0xFF
            sense[2] = buf[13].toInt() and 0xFF
        } else {
            sense.fill(0)
        }
    }

    private fun clearHalt(ep: UsbEndpoint) {
        conn.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 1000)
    }

    private fun resetRecovery() {
        conn.controlTransfer(0x21, 0xFF, 0, intf.id, null, 0, 2000)
        clearHalt(epIn)
        clearHalt(epOut)
    }

    // ------------------------------------------------------ called from C

    /** MMC command from libdvdcss. Returns 0 on success. */
    @Suppress("unused")
    fun scsiCmd(cdb: ByteArray, buf: ByteArray?, len: Int, dir: Int): Int {
        var r = command(cdb, buf, 0, len, dir)
        if (r == CHECK && sense[0] == 6) r = command(cdb, buf, 0, len, dir) // unit attention
        if (r != OK) DLog.add("cmd %02X fmt %02X failed: %s".f(cdb[0].toInt() and 0xFF, cdb.getOrElse(10) { 0 }.toInt() and 0xFF, senseText()))
        return if (r == OK) 0 else -1
    }

    /** Raw sector read for libdvdcss. Unreadable sectors are returned as zeros, quickly. */
    @Suppress("unused")
    fun readRaw(lba: Long, count: Int, out: ByteArray): Int {
        var done = 0
        var transportErrors = 0
        while (done < count) {
            val n = minOf(READ_BATCH, count - done)
            if (badChunks.contains(lba + done)) {
                consecutiveSkips++
                java.util.Arrays.fill(out, done * 2048, (done + n) * 2048, 0); done += n; continue
            }
            if (read10(lba + done, n, out, done * 2048)) { consecutiveSkips = 0; done += n; continue }
            if (sense.all { it == 0 } && ++transportErrors >= 3) return if (done > 0) done else -1
            // Hardware timeout (4/3E) or copy protection refusal (5/6F): retrying only wastes a minute.
            val hopeless = (sense[0] == 4 && sense[1] == 0x3E) || (sense[0] == 5 && sense[1] == 0x6F) || sense.all { it == 0 }
            DLog.readErrors++
            DLog.add("read ${lba + done} x$n failed: ${senseText()}")
            if (!stateLogged && !sense.all { it == 0 }) {
                stateLogged = true
                val err = senseText()
                DLog.add("drive state: ASF=${asf()} ${rpcState() ?: "no RPC"} disc regions=${discRegions()}")
                DLog.add("(first error was $err)")
            }
            if (hopeless || !read10(lba + done, n, out, done * 2048)) {
                // Damaged or protected area: skip it (zeros) instead of stalling playback.
                badChunks.add(lba + done)
                consecutiveSkips++
                java.util.Arrays.fill(out, done * 2048, (done + n) * 2048, 0)
                DLog.add("skipped unreadable sectors ${lba + done}..${lba + done + n - 1}")
            }
            done += n
        }
        return done
    }

    private val badChunks = HashSet<Long>()
    private var stateLogged = false
    /** Chunks skipped in a row: a long run means the drive refuses the protected data. */
    @Volatile var consecutiveSkips = 0

    fun readData(lba: Long, count: Int, out: ByteArray): Int {
        if (lba < 0 || count !in 1..32 || out.size < count * 2048) return -1
        return if (read10(lba, count, out, 0)) count else -1
    }

    fun readAudio(lba: Long, count: Int, out: ByteArray): Int {
        if (lba < 0 || count !in 1..16 || out.size < count * 2352) return -1
        val x = lba.toInt()
        val cdb = byteArrayOf(0xBE.toByte(), 0x04, (x ushr 24).toByte(), (x ushr 16).toByte(), (x ushr 8).toByte(), x.toByte(), 0, 0, count.toByte(), 0x10, 0, 0)
        return if (command(cdb, out, 0, count * 2352, DIR_IN) == OK) count else -1
    }

    /** Raw TOC: (track number, control bits, start LBA); track 0xAA is the lead-out. */
    fun tocEntries(): List<Triple<Int, Int, Long>> {
        val b = ByteArray(804)
        val c = byteArrayOf(0x43, 0, 0, 0, 0, 0, 0, (b.size ushr 8).toByte(), b.size.toByte(), 0)
        if (command(c, b, 0, b.size, DIR_IN) != OK) return emptyList()
        val end = minOf(b.size, ((b[0].toInt() and 255) shl 8) + (b[1].toInt() and 255) + 2)
        val tracks = mutableListOf<Triple<Int, Int, Long>>()
        for (i in 4 until end - 7 step 8) {
            val lba = (0..3).fold(0L) { v, j -> (v shl 8) or (b[i+4+j].toLong() and 255) }
            tracks.add(Triple(b[i+2].toInt() and 255, b[i+1].toInt() and 4, lba))
        }
        return tracks
    }

    fun audioTracks(): List<Pair<Int, Extent>> {
        val tracks = tocEntries()
        return tracks.zipWithNext().mapNotNull { (a, z) -> if (a.first in 1..99 && a.second == 0 && z.third > a.third) a.first to Extent(a.third, z.third-a.third) else null }
    }

    private fun read10(lba: Long, count: Int, out: ByteArray, off: Int, timeoutMs: Int = 15000): Boolean {
        val l = lba.toInt()
        val cdb = byteArrayOf(
            0x28, 0, (l ushr 24).toByte(), (l ushr 16).toByte(), (l ushr 8).toByte(), l.toByte(),
            0, (count ushr 8).toByte(), count.toByte(), 0
        )
        return command(cdb, out, off, count * 2048, DIR_IN, timeoutMs) == OK
    }

    /**
     * Asks the drive to spin at about DVD 2x. Plenty for video, quieter, and far more
     * reliable on a TV USB port with limited power. Best effort: ignored if unsupported.
     */
    fun limitSpeed(kbPerSec: Int = 2770) {
        val desc = ByteArray(28)
        fun put(o: Int, v: Int) { desc[o] = (v ushr 24).toByte(); desc[o + 1] = (v ushr 16).toByte(); desc[o + 2] = (v ushr 8).toByte(); desc[o + 3] = v.toByte() }
        put(8, -1)              // end LBA
        put(12, kbPerSec); put(16, 1000)  // read size (kB) per read time (ms)
        put(20, kbPerSec); put(24, 1000)
        val streaming = byteArrayOf(0xB6.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 28, 0)
        val r1 = command(streaming, desc, 0, 28, DIR_OUT, 5000)
        val sp = byteArrayOf(0xBB.toByte(), 0, (kbPerSec ushr 8).toByte(), kbPerSec.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0, 0, 0, 0, 0, 0)
        val r2 = command(sp, null, 0, 0, DIR_NONE, 5000)
        DLog.add("speed limit ${kbPerSec}kB/s: streaming=${r1 == OK} cdspeed=${r2 == OK}")
    }

    fun senseText(): String =
        if (sense.all { it == 0 }) "USB transport error"
        else "sense %X/%02X/%02X".f(sense[0], sense[1], sense[2])

    // ------------------------------------------------------ DVD region (RPC)

    class Rpc(val type: Int, val changesLeft: Int, val regionMask: Int, val rpc2: Boolean) {
        /** Region number the drive is locked to, or 0 when not set. */
        val region: Int get() {
            val allowed = (0 until 8).filter { (regionMask shr it) and 1 == 0 }
            return if (allowed.size == 1) allowed[0] + 1 else 0
        }
        val unset: Boolean get() = rpc2 && (type == 0 || regionMask == 0xFF)
        override fun toString() = "RPC${if (rpc2) "-II" else "-I"} type=$type changes=$changesLeft mask=%02X region=$region".f(regionMask)
    }

    /** REPORT KEY format 8. Null when the drive has no region control (RPC-1). */
    fun rpcState(): Rpc? {
        val buf = ByteArray(8)
        val cdb = byteArrayOf(0xA4.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 8, 0x08, 0)
        if (command(cdb, buf, 0, 8, DIR_IN) != OK) return null
        val b4 = buf[4].toInt() and 0xFF
        return Rpc((b4 ushr 6) and 3, b4 and 7, buf[5].toInt() and 0xFF, buf[6].toInt() == 1)
    }

    /** Regions the inserted disc may be played in (from READ DVD STRUCTURE, copyright info). */
    fun discRegions(): List<Int> {
        val buf = ByteArray(8)
        val cdb = byteArrayOf(0xAD.toByte(), 0, 0, 0, 0, 0, 0, 0x01, 0, 8, 0, 0)
        if (command(cdb, buf, 0, 8, DIR_IN) != OK) return emptyList()
        val rmi = buf[5].toInt() and 0xFF
        return (0 until 8).filter { (rmi shr it) and 1 == 0 }.map { it + 1 }
    }

    /** Authentication Success Flag: 1 when the drive will hand out protected (CSS) sectors. */
    fun asf(): Int {
        val buf = ByteArray(8)
        val cdb = byteArrayOf(0xA4.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 8, 0x05, 0)
        return if (command(cdb, buf, 0, 8, DIR_IN, 5000) == OK) buf[7].toInt() and 1 else -1
    }

    /** SEND KEY format 6: sets the drive region. Uses one of the drive's limited changes. */
    fun setRegion(region: Int): Boolean {
        val buf = ByteArray(8)
        buf[1] = 6
        buf[4] = (0xFF xor (1 shl (region - 1))).toByte()
        val cdb = byteArrayOf(0xA3.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 8, 0x06, 0)
        val ok = command(cdb, buf, 0, 8, DIR_OUT) == OK
        DLog.add("set region $region -> ${if (ok) "OK" else senseText()}")
        return ok
    }

    // -------------------------------------------------------- drive state

    enum class Ready { READY, NO_DISC, BUSY, GONE }

    fun testUnitReady(): Ready {
        val r = command(byteArrayOf(0, 0, 0, 0, 0, 0), null, 0, 0, DIR_NONE, 10000)
        return when {
            r == OK -> Ready.READY
            r == ERR -> Ready.GONE
            sense[0] == 2 && sense[1] == 0x3A -> Ready.NO_DISC
            else -> Ready.BUSY
        }
    }

    fun loadOrEject(eject: Boolean) {
        if (eject) command(byteArrayOf(0x1E, 0, 0, 0, 0, 0), null, 0, 0, DIR_NONE) // allow removal
        command(byteArrayOf(0x1B, 0, 0, 0, (if (eject) 0x02 else 0x03).toByte(), 0), null, 0, 0, DIR_NONE, 20000)
    }
}
