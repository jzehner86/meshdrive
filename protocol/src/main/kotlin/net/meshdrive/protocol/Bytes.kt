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
    return cleanText(String(this, from, stop - from, Charsets.UTF_8))
}

/** MeshCore node names are at most 32 bytes in firmware; nothing legitimate is longer. */
const val MAX_TEXT_CHARS = 32

/**
 * Text from the radio or from other nodes over the air is untrusted. Drop control and
 * format characters (including bidi overrides such as U+202E that can make one name look
 * like another), line/paragraph separators and unpaired surrogates, and cap the length.
 */
fun cleanText(s: String, maxChars: Int = MAX_TEXT_CHARS): String {
    val sb = StringBuilder(minOf(s.length, maxChars))
    var i = 0
    while (i < s.length && sb.length < maxChars) {
        val cp = s.codePointAt(i)
        i += Character.charCount(cp)
        when (Character.getType(cp)) {
            Character.CONTROL.toInt(), Character.FORMAT.toInt(), Character.SURROGATE.toInt(),
            Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt(),
            Character.UNASSIGNED.toInt(), Character.PRIVATE_USE.toInt() -> continue
        }
        if (sb.length + Character.charCount(cp) > maxChars) break
        sb.appendCodePoint(cp)
    }
    return sb.toString().trim()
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
