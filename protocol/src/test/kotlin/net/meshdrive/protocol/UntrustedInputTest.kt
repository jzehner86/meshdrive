package net.meshdrive.protocol

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Everything from the radio, and from other nodes over the air, is untrusted input. */
class UntrustedInputTest {

    @Test fun cleanTextDropsControlAndBidiAndCapsLength() {
        assertEquals("abcdef", cleanText("abc‮def"))
        assertEquals("ab", cleanText("a\u0000\u0007\n\r\tb"))
        assertEquals("ab", cleanText("a  b"))
        assertEquals("x".repeat(MAX_TEXT_CHARS), cleanText("x".repeat(500)))
        assertEquals("Hill 🔁", cleanText("Hill 🔁"))
    }

    @Test fun advertNameIsCleaned() {
        val body = ByteArray(100) + byteArrayOf((0x80 or 0x02).toByte()) +
            "Evil‮gnp.exe-and-a-very-long-name-that-keeps-going".toByteArray()
        val raw = byteArrayOf(((0x04 shl 2) or 1).toByte(), 0) + body
        val name = RawPacket.parse(raw)!!.advert!!.name!!
        assertTrue(name.none { Character.getType(it) == Character.FORMAT.toInt() })
        assertTrue(name.length <= MAX_TEXT_CHARS)
    }

    @Test fun malformedFramesNeverThrow() {
        for (code in 0..255) for (len in 1..200) {
            val f = ByteArray(len) { if (it == 0) code.toByte() else 0xFF.toByte() }
            val parsed = Frame.parse(f)
            if (parsed is Frame.ControlData) DiscoverReply.from(parsed)
        }
        val r = Random(7)
        val lookup = DriveLog.NodeLookup { null }
        repeat(200_000) {
            val raw = r.nextBytes(r.nextInt(0, 200))
            val p = RawPacket.parse(raw)
            p?.via; p?.srcId; p?.advert
            DriveLog.rx(0, null, Frame.RxLog(0.0, 0, raw), lookup)
            val f = Frame.parse(byteArrayOf(r.nextInt(256).toByte()) + raw)
            if (f is Frame.ControlData) DiscoverReply.from(f)
        }
    }
}
