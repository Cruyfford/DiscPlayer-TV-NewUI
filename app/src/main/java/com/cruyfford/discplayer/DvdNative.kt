package com.cruyfford.discplayer

/** libdvdcss (CSS authentication + decryption) running on top of [UsbScsi]. */
object DvdNative {
    init { System.loadLibrary("discnative") }

    @JvmStatic external fun nativeOpen(scsi: UsbScsi): Boolean
    @JvmStatic external fun nativeClose()
    @JvmStatic external fun nativeIsScrambled(): Boolean
    /** Reads [count] sectors at [lba]. keyStart = first sector of the title to decrypt with, or -1 for raw. */
    @JvmStatic external fun nativeRead(lba: Long, count: Int, out: ByteArray, keyStart: Int): Int
    @JvmStatic external fun nativeError(): String
}
