package net.meshdrive.protocol

/** Little-endian helpers. MeshCore frames are little-endian throughout. */
internal fun ByteArray.u8(i: Int): Int = this[i].toInt() and 0xFF
internal fun ByteArray.i8(i: Int): Int = this[i].toInt()
internal fun ByteArray.u32le(i: Int): Long =
    (u8(i).toLong()) or (u8(i + 1).toLong() shl 8) or (u8(i + 2).toLong() shl 16) or (u8(i + 3).toLong() shl 24)
internal fun ByteArray.i32le(i: Int): Int =
    u8(i) or (u8(i + 1) shl 8) or (u8(i + 2) shl 16) or (u8(i + 3) shl 24)

internal fun ByteArray.cString(from: Int, maxLen: Int): String {
    val end = minOf(size, from + maxLen)
    if (from >= end) return ""
    var stop = from
    while (stop < end && this[stop].toInt() != 0) stop++
    return String(this, from, stop - from, Charsets.UTF_8)
}

internal fun putU32le(out: ByteArray, at: Int, v: Long) {
    out[at] = (v and 0xFF).toByte()
    out[at + 1] = ((v shr 8) and 0xFF).toByte()
    out[at + 2] = ((v shr 16) and 0xFF).toByte()
    out[at + 3] = ((v shr 24) and 0xFF).toByte()
}

fun ByteArray.toHex(from: Int = 0, len: Int = size - from): String {
    val sb = StringBuilder(len * 2)
    for (k in from until from + len) {
        val b = this[k].toInt() and 0xFF
        sb.append("0123456789abcdef"[b shr 4]).append("0123456789abcdef"[b and 0xF])
    }
    return sb.toString()
}

fun hexToBytes(hex: String): ByteArray {
    require(hex.length % 2 == 0) { "odd hex length" }
    return ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
