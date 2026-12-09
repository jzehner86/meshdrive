package net.meshdrive.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProtocolTest {
    private fun le32(v: Long) = ByteArray(4).also { putU32le(it, 0, v) }
    private val key = ByteArray(32) { (0xA3 + it).toByte() }

    @Test fun discoverRequestBytes() {
        val f = Commands.discoverRepeaters(0x11223344)
        assertEquals("378004" + "44332211", f.toHex())
    }

    @Test fun appStartAndQuery() {
        assertEquals("1603", Commands.deviceQuery().toHex())
        val a = Commands.appStart("MD")
        assertEquals(10, a.size)
        assertEquals(1, a[0].toInt())
        assertEquals("MD", String(a, 8, 2))
    }

    @Test fun parsesDiscoverReply() {
        // push: code, snr*4 (-24 => -6.0), rssi (-108), path_len 0, payload
        val payload = byteArrayOf(0x92.toByte(), (-10).toByte()) + le32(0x11223344) + key
        val frame = byteArrayOf(0x8E.toByte(), (-24).toByte(), (-108).toByte(), 0) + payload
        val parsed = Frame.parse(frame)
        assertTrue(parsed is Frame.ControlData)
        val r = assertNotNull(DiscoverReply.from(parsed))
        assertEquals(0x11223344L, r.tag)
        assertEquals(AdvType.REPEATER, r.nodeType)
        assertEquals(-2.5, r.snrOut)
        assertEquals(-6.0, r.snrBack)
        assertEquals(-108, r.rssi)
        assertEquals(key.toHex(), r.publicKey.toHex())
    }

    private fun advertPayload(name: String, lat: Double?, lon: Double?): ByteArray {
        var flags = 0x80 or AdvType.REPEATER
        var data = byteArrayOf()
        if (lat != null && lon != null) {
            flags = flags or 0x10
            data += le32((lat * 1e6).toLong()) + le32((lon * 1e6).toLong())
        }
        return key + le32(1765000000) + ByteArray(64) + byteArrayOf(flags.toByte()) + data + name.toByteArray()
    }

    @Test fun parsesFloodAdvertWithPath() {
        // header: route flood(1), type advert(4<<2)
        val header = (0x04 shl 2) or 1
        val raw = byteArrayOf(header.toByte(), 2, 0x7f, 0x12) + advertPayload("Story City RPT", 42.18, -93.59)
        val pkt = assertNotNull(RawPacket.parse(raw))
        assertEquals("advert", pkt.typeName)
        assertEquals(listOf("7f", "12"), pkt.path)
        assertEquals("12", pkt.via)
        val adv = assertNotNull(pkt.advert)
        assertEquals("Story City RPT", adv.name)
        assertEquals(42.18, adv.lat!!, 1e-6)
        assertEquals(-93.59, adv.lon!!, 1e-6)
    }

    @Test fun zeroHopAdvertViaIsSender() {
        val header = (0x04 shl 2) or 1
        val raw = byteArrayOf(header.toByte(), 0) + advertPayload("X", null, null)
        val pkt = assertNotNull(RawPacket.parse(raw))
        assertEquals("a3", pkt.via)
    }

    @Test fun twoBytePathHashes() {
        val header = (0x05 shl 2) or 1 // grp_txt flood
        val pl = (1 shl 6) or 2 // hash size 2, 2 hops
        val raw = byteArrayOf(header.toByte(), pl.toByte(), 1, 2, 3, 4, 9, 9, 9)
        val pkt = assertNotNull(RawPacket.parse(raw))
        assertEquals(listOf("0102", "0304"), pkt.path)
        assertEquals("0304", pkt.via)
    }

    @Test fun directPacketHasNoVia() {
        val header = (0x02 shl 2) or 2
        val raw = byteArrayOf(header.toByte(), 0, 0x55, 0x66, 1, 2, 3)
        val pkt = assertNotNull(RawPacket.parse(raw))
        assertNull(pkt.via)
        assertEquals("66", pkt.srcId)
    }

    @Test fun transportCodesSkipped() {
        val header = (0x05 shl 2) or 0 // transport flood
        val raw = byteArrayOf(header.toByte(), 1, 2, 3, 4, 1, 0x42, 9, 9)
        val pkt = assertNotNull(RawPacket.parse(raw))
        assertEquals(listOf("42"), pkt.path)
    }

    @Test fun parsesSelfInfo() {
        val f = byteArrayOf(5, 1, 22, 30) + key + le32(42_000_000) + le32((-93_500_000).toLong() and 0xFFFFFFFFL) +
            byteArrayOf(0, 0, 0, 0) + le32(910_525) + le32(62_500) + byteArrayOf(7, 5) + "Josh M1".toByteArray()
        val s = Frame.parse(f) as Frame.SelfInfo
        assertEquals(910.525, s.freqMhz, 1e-9)
        assertEquals(62.5, s.bwKhz, 1e-9)
        assertEquals(7, s.sf)
        assertEquals(22, s.txPowerDbm)
        assertEquals(-93.5, s.lon, 1e-9)
        assertEquals("Josh M1", s.name)
    }

    @Test fun parsesContact() {
        val name = "Ames North".toByteArray().copyOf(32)
        val f = byteArrayOf(3) + key + byteArrayOf(2, 0, 0xFF.toByte()) + ByteArray(64) + name + le32(0) +
            le32(42_000_000) + le32(0) + le32(0)
        val c = Frame.parse(f) as Frame.Contact
        assertEquals("Ames North", c.name)
        assertEquals(2, c.type)
        assertEquals(42.0, c.lat, 1e-9)
    }

    @Test fun rxLineHasAdvertPosition() {
        val header = (0x04 shl 2) or 1
        val raw = byteArrayOf(header.toByte(), 0) + advertPayload("R1", 42.1, -93.2)
        val rx = Frame.parse(byteArrayOf(0x88.toByte(), (-17).toByte(), (-112).toByte()) + raw) as Frame.RxLog
        val fix = Fix(1_765_000_000_000, 42.0, -93.0)
        val line = DriveLog.rx(1_765_000_001_250, fix, rx) { null }
        assertTrue(line.startsWith("{\"type\":\"rx\",\"t\":\"2025-12-06T05:46:41.250Z\""), line)
        assertTrue(line.contains("\"snr\":-4.25"), line)
        assertTrue(line.contains("\"fix_age_s\":1.3") || line.contains("\"fix_age_s\":1.2"), line)
        assertTrue(line.contains("\"via\":\"a3\""), line)
        assertTrue(line.contains("\"src_role\":\"repeater\""), line)
        assertTrue(line.contains("\"src_lat\":42.1,\"src_lon\":-93.2"), line)
    }

    @Test fun probeLines() {
        val r1 = DiscoverReply(1, 2, key, -2.5, -6.0, -108)
        val r2 = DiscoverReply(1, 2, ByteArray(32) { 0x7f }, 3.0, 1.0, -90)
        val line = DriveLog.probe(1_765_000_000_000, null, 0xabcdef01, 12000, listOf(r1, r2), { if (it.startsWith("7f")) DriveLog.NodeInfo("Hill", "repeater") else null })
        assertTrue(line.contains("\"ok\":true,\"heard\":2,\"snr_out\":3,\"snr_back\":1,\"rssi\":-90,\"target\":\"7f\",\"target_name\":\"Hill\""), line)
        assertTrue(line.contains("\"tag\":\"abcdef01\""), line)
        val none = DriveLog.probe(1_765_000_000_000, null, 1, 12000, emptyList(), { null })
        assertTrue(none.contains("\"ok\":false,\"err\":\"timeout\""), none)
    }

    @Test fun nodeLineAndProbePositions() {
        val info = DriveLog.NodeInfo("Hill", "repeater", 42.5, -93.25)
        val line = DriveLog.node(1_765_000_000_000, key.toHex(), info, "contacts")
        assertTrue(line.contains("\"type\":\"node\""), line)
        assertTrue(line.contains("\"src_lat\":42.5,\"src_lon\":-93.25"), line)
        val noPos = DriveLog.node(1_765_000_000_000, key.toHex(), DriveLog.NodeInfo("X", "repeater", 0.0, 0.0), "contacts")
        assertTrue(!noPos.contains("src_lat"), noPos)
        val r = DiscoverReply(1, 2, key, -2.5, -6.0, -108)
        val p = DriveLog.probe(1_765_000_000_000, null, 1, 12000, listOf(r), { info })
        assertTrue(p.contains("\"target_lat\":42.5,\"target_lon\":-93.25"), p)
        assertTrue(p.contains("\"rssi\":-108,\"src_lat\":42.5"), p)
    }

    @Test fun isoAlwaysHasMillis() {
        assertEquals("2025-12-06T05:46:40.000Z", DriveLog.iso(1_765_000_000_000))
    }
}
