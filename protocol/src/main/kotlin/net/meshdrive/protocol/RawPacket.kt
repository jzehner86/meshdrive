package net.meshdrive.protocol

/**
 * An over-the-air MeshCore packet, as carried in PUSH_CODE_LOG_RX_DATA.
 *
 * Layout (src/Packet.cpp readFrom): header(1) [transport codes(4) if transport route]
 * path_len(1) path(hashSize * hashCount) payload(rest).
 * path_len: low 6 bits = hop count, high 2 bits = hash size - 1 (firmware 1.11+).
 */
class RawPacket private constructor(
    val header: Int,
    val hashSize: Int,
    val path: List<String>,
    val payload: ByteArray,
) {
    val routeType: Int get() = header and 0x03
    val payloadType: Int get() = (header shr 2) and 0x0F
    val isFlood: Boolean get() = routeType == ROUTE_TRANSPORT_FLOOD || routeType == ROUTE_FLOOD

    val routeName: String get() = if (isFlood) "flood" else "direct"

    val typeName: String
        get() = when (payloadType) {
            0x00 -> "req"
            0x01 -> "resp"
            0x02 -> "txt"
            0x03 -> "ack"
            0x04 -> "advert"
            0x05 -> "grp_txt"
            0x06 -> "grp_data"
            0x07 -> "anon_req"
            0x08 -> "path"
            0x09 -> "trace"
            0x0B -> "control"
            else -> "other"
        }

    /** Parsed advert body, when this is an advert. */
    val advert: Advert? by lazy { if (payloadType == 0x04) Advert.parse(payload) else null }

    /**
     * Hex id of the sender, as much as the packet shows: the full public key for adverts,
     * a 1-byte hash for txt/req/resp/path (payload version 1), otherwise null.
     */
    val srcId: String?
        get() = when {
            advert != null -> advert!!.publicKey.toHex()
            payloadType in setOf(0x00, 0x01, 0x02, 0x08) && payload.size >= 2 -> payload.toHex(1, 1)
            else -> null
        }

    /**
     * The node whose transmission we actually decoded. For flood packets that is the last
     * repeater in the path, or the original sender when the path is empty. Unknown for
     * direct-routed packets, because repeaters strip themselves from the path as they forward.
     */
    val via: String?
        get() {
            if (!isFlood) return null
            if (path.isNotEmpty()) return path.last()
            val src = srcId ?: return null
            val n = minOf(src.length, hashSize * 2)
            return src.substring(0, n)
        }

    companion object {
        const val ROUTE_TRANSPORT_FLOOD = 0
        const val ROUTE_FLOOD = 1
        const val ROUTE_DIRECT = 2
        const val ROUTE_TRANSPORT_DIRECT = 3

        fun parse(raw: ByteArray): RawPacket? {
            if (raw.size < 2) return null
            var i = 0
            val header = raw.u8(i++)
            val route = header and 0x03
            if (route == ROUTE_TRANSPORT_FLOOD || route == ROUTE_TRANSPORT_DIRECT) i += 4
            if (i >= raw.size) return null
            val pl = raw.u8(i++)
            val hashSize = (pl shr 6) + 1
            val count = pl and 63
            if (hashSize > 3) return null // reserved encoding
            val pathBytes = hashSize * count
            if (i + pathBytes > raw.size) return null
            val path = (0 until count).map { raw.toHex(i + it * hashSize, hashSize) }
            i += pathBytes
            if (i >= raw.size) return null
            return RawPacket(header, hashSize, path, raw.copyOfRange(i, raw.size))
        }
    }
}

/** Advert payload: pub_key(32) timestamp(4) signature(64) app_data. */
data class Advert(
    val publicKey: ByteArray,
    val timestamp: Long,
    val nodeType: Int,
    val name: String?,
    val lat: Double?,
    val lon: Double?,
) {
    companion object {
        private const val LATLON = 0x10
        private const val FEAT1 = 0x20
        private const val FEAT2 = 0x40
        private const val NAME = 0x80

        fun parse(p: ByteArray): Advert? {
            if (p.size < 32 + 4 + 64 + 1) return null
            val pk = p.copyOfRange(0, 32)
            val ts = p.u32le(32)
            var i = 100
            val flags = p.u8(i++)
            var lat: Double? = null
            var lon: Double? = null
            if (flags and LATLON != 0 && p.size >= i + 8) {
                lat = p.i32le(i) / 1e6; lon = p.i32le(i + 4) / 1e6; i += 8
            }
            if (flags and FEAT1 != 0) i += 2
            if (flags and FEAT2 != 0) i += 2
            val name = if (flags and NAME != 0 && i < p.size) String(p, i, p.size - i, Charsets.UTF_8).trimEnd('\u0000') else null
            return Advert(pk, ts, flags and 0x0F, name, lat, lon)
        }
    }
}
