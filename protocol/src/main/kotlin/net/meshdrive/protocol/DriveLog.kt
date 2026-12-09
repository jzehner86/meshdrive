package net.meshdrive.protocol

import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Builds lines of the drive-log format the coverage map viewer reads
 * (project file coverage-viewer/drive-log-format.md, v1): JSON Lines, one event per line.
 */
class Json {
    private val sb = StringBuilder("{")
    private var first = true

    private fun key(k: String) {
        if (!first) sb.append(',')
        first = false
        quote(sb, k); sb.append(':')
    }

    fun put(k: String, v: String?): Json { if (v != null) { key(k); quote(sb, v) }; return this }
    fun put(k: String, v: Boolean?): Json { if (v != null) { key(k); sb.append(v) }; return this }
    fun put(k: String, v: Int?): Json { if (v != null) { key(k); sb.append(v) }; return this }
    fun put(k: String, v: Long?): Json { if (v != null) { key(k); sb.append(v) }; return this }
    fun put(k: String, v: Double?, decimals: Int = 2): Json {
        if (v != null && !v.isNaN() && !v.isInfinite()) { key(k); sb.append(num(v, decimals)) }
        return this
    }
    fun put(k: String, v: Json?): Json { if (v != null) { key(k); sb.append(v.toString()) }; return this }
    fun putStrings(k: String, v: List<String>?): Json {
        if (v != null) {
            key(k); sb.append('[')
            v.forEachIndexed { idx, s -> if (idx > 0) sb.append(','); quote(sb, s) }
            sb.append(']')
        }
        return this
    }
    fun putObjects(k: String, v: List<Json>?): Json {
        if (v != null) { key(k); sb.append('[').append(v.joinToString(",")).append(']') }
        return this
    }

    override fun toString(): String = "$sb}"

    companion object {
        fun num(v: Double, decimals: Int): String {
            val s = String.format(Locale.US, "%.${decimals}f", v)
            if (!s.contains('.')) return s
            return s.trimEnd('0').trimEnd('.').let { if (it == "-0") "0" else it }
        }

        private fun quote(sb: StringBuilder, s: String) {
            sb.append('"')
            for (c in s) {
                when (c) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> if (c < ' ') sb.append(String.format(Locale.US, "\\u%04x", c.code)) else sb.append(c)
                }
            }
            sb.append('"')
        }
    }
}

/** A GPS fix, platform independent. */
data class Fix(
    val timeMillis: Long,
    val lat: Double,
    val lon: Double,
    val accuracyM: Double? = null,
    val altitudeM: Double? = null,
    val speedMps: Double? = null,
    val bearingDeg: Double? = null,
)

/** Builds each event line. [nowMillis] is wall-clock time of the event. */
object DriveLog {
    const val FORMAT = "meshcore-drive-log"
    const val VERSION = 1

    fun iso(millis: Long): String = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(millis).truncatedTo(java.time.temporal.ChronoUnit.MILLIS))
        .let { if (it.length == 20) it.dropLast(1) + ".000Z" else it }

    private fun base(type: String, nowMillis: Long, fix: Fix?): Json {
        val j = Json().put("type", type).put("t", iso(nowMillis))
        if (fix != null) {
            j.put("lat", fix.lat, 6).put("lon", fix.lon, 6)
            j.put("fix_age_s", (nowMillis - fix.timeMillis).coerceAtLeast(0) / 1000.0, 1)
        }
        return j
    }

    fun session(
        nowMillis: Long,
        sessionId: String,
        appVersion: String,
        device: Frame.DeviceInfo?,
        self: Frame.SelfInfo?,
        probeIntervalS: Int?,
        vehicle: String,
        notes: String,
    ): String {
        val radio = Json()
            .put("model", device?.manufacturer)
            .put("fw", device?.fwVersion)
            .put("fw_ver_code", device?.fwVerCode)
            .put("name", self?.name)
            .put("pubkey", self?.publicKey?.toHex())
        val lora = self?.let {
            Json().put("freq_mhz", it.freqMhz, 3).put("bw_khz", it.bwKhz, 1)
                .put("sf", it.sf).put("cr", it.cr).put("tx_dbm", it.txPowerDbm)
        }
        val probe = Json().put("method", if (probeIntervalS != null) "discover" else "none")
            .put("interval_s", probeIntervalS)
        return Json().put("type", "session").put("t", iso(nowMillis))
            .put("format", FORMAT).put("v", VERSION)
            .put("session_id", sessionId).put("app", "MeshDrive $appVersion")
            .put("radio", radio).put("lora", lora).put("probe", probe)
            .put("vehicle", vehicle).put("notes", notes)
            .toString()
    }

    fun gps(fix: Fix): String = Json().put("type", "gps").put("t", iso(fix.timeMillis))
        .put("lat", fix.lat, 6).put("lon", fix.lon, 6)
        .put("acc", fix.accuracyM, 1).put("alt", fix.altitudeM, 1)
        .put("spd", fix.speedMps, 1).put("hdg", fix.bearingDeg?.let { Math.round(it).toInt() })
        .toString()

    /** Contact lookup: hex public key prefix -> (name, role, lat, lon). */
    fun interface NodeLookup {
        fun find(idHex: String): NodeInfo?
    }

    /** What we know about a node. lat/lon are the node's own advertised position, if any. */
    data class NodeInfo(val name: String?, val role: String?, val lat: Double? = null, val lon: Double? = null) {
        val hasPosition: Boolean get() = lat != null && lon != null && !(lat == 0.0 && lon == 0.0)
    }

    /**
     * A known node and its advertised position, from the radio's contact list or an advert.
     * Lets the viewer place repeaters even when no advert was heard during the drive
     * (repeaters only flood an advert every few hours).
     */
    fun node(nowMillis: Long, publicKeyHex: String, info: NodeInfo, source: String): String =
        Json().put("type", "node").put("t", iso(nowMillis))
            .put("src", publicKeyHex).put("id", publicKeyHex.take(2))
            .put("src_name", info.name).put("src_role", info.role)
            .put("src_lat", if (info.hasPosition) info.lat else null, 6)
            .put("src_lon", if (info.hasPosition) info.lon else null, 6)
            .put("source", source)
            .toString()

    fun rx(nowMillis: Long, fix: Fix?, rx: Frame.RxLog, lookup: NodeLookup): String {
        val j = base("rx", nowMillis, fix).put("snr", rx.snr).put("rssi", rx.rssi)
        val pkt = RawPacket.parse(rx.raw)
        if (pkt == null) {
            return j.put("ptype", "unparsed").put("raw", rx.raw.toHex()).toString()
        }
        j.put("ptype", pkt.typeName).put("route", pkt.routeName).putStrings("path", pkt.path)
        pkt.via?.let { via ->
            j.put("via", via)
            lookup.find(via)?.name?.let { j.put("via_name", it) }
        }
        val adv = pkt.advert
        if (adv != null) {
            j.put("src", adv.publicKey.toHex()).put("src_name", adv.name)
                .put("src_role", AdvType.role(adv.nodeType))
            if (adv.lat != null && adv.lon != null && !(adv.lat == 0.0 && adv.lon == 0.0)) {
                j.put("src_lat", adv.lat, 6).put("src_lon", adv.lon, 6)
            }
        } else {
            pkt.srcId?.let { src ->
                j.put("src", src)
                lookup.find(src)?.let { j.put("src_name", it.name).put("src_role", it.role) }
            }
        }
        return j.toString()
    }

    fun probe(
        sentMillis: Long,
        fix: Fix?,
        tag: Long,
        windowMs: Long,
        replies: List<DiscoverReply>,
        lookup: NodeLookup,
        err: String? = null,
    ): String {
        val j = base("probe", sentMillis, fix).put("method", "discover")
            .put("tag", String.format(Locale.US, "%08x", tag))
        if (err != null) {
            return j.put("ok", false).put("err", err).put("heard", 0).toString()
        }
        if (replies.isEmpty()) {
            return j.put("ok", false).put("err", "timeout").put("heard", 0).put("window_ms", windowMs).toString()
        }
        val best = replies.maxBy { minOf(it.snrOut, it.snrBack) }
        val items = replies.map { r ->
            val key = r.publicKey.toHex()
            val info = lookup.find(key)
            Json().put("node", key).put("id", key.substring(0, 2)).put("name", info?.name)
                .put("snr_out", r.snrOut).put("snr_back", r.snrBack).put("rssi", r.rssi)
                .put("src_lat", if (info?.hasPosition == true) info.lat else null, 6)
                .put("src_lon", if (info?.hasPosition == true) info.lon else null, 6)
        }
        val bestKey = best.publicKey.toHex()
        val bestInfo = lookup.find(bestKey)
        return j.put("ok", true).put("heard", replies.size)
            .put("snr_out", best.snrOut).put("snr_back", best.snrBack).put("rssi", best.rssi)
            .put("target", bestKey.substring(0, 2)).put("target_name", bestInfo?.name)
            .put("target_lat", if (bestInfo?.hasPosition == true) bestInfo.lat else null, 6)
            .put("target_lon", if (bestInfo?.hasPosition == true) bestInfo.lon else null, 6)
            .putObjects("replies", items).put("window_ms", windowMs)
            .toString()
    }

    fun status(nowMillis: Long, fix: Fix?, event: String, detail: String? = null): String =
        base("status", nowMillis, fix).put("event", event).put("detail", detail).toString()

    fun mark(nowMillis: Long, fix: Fix?, text: String): String =
        base("mark", nowMillis, fix).put("text", text).toString()

    fun end(nowMillis: Long, reason: String): String =
        Json().put("type", "end").put("t", iso(nowMillis)).put("reason", reason).toString()
}
