package net.meshdrive.protocol

/**
 * MeshCore companion-radio protocol, the subset a drive tester needs.
 *
 * Source of truth: MeshCore firmware examples/companion_radio/MyMesh.cpp (checked against
 * v1.19.0, FIRMWARE_VER_CODE 14, December 2026). Over BLE every GATT write is one command
 * frame and every notification is one response or push frame, with no extra framing.
 */
object Cmd {
    const val APP_START = 1
    const val GET_CONTACTS = 4
    const val SET_DEVICE_TIME = 6
    const val SEND_SELF_ADVERT = 7
    const val GET_BATT_AND_STORAGE = 20
    const val DEVICE_QUERY = 22
    const val SEND_CONTROL_DATA = 55 // firmware ver code 8+
}

object Resp {
    const val OK = 0
    const val ERR = 1
    const val CONTACTS_START = 2
    const val CONTACT = 3
    const val END_OF_CONTACTS = 4
    const val SELF_INFO = 5
    const val SENT = 6
    const val BATT_AND_STORAGE = 12
    const val DEVICE_INFO = 13
}

object Push {
    const val ADVERT = 0x80
    const val PATH_UPDATED = 0x81
    const val SEND_CONFIRMED = 0x82
    const val MSG_WAITING = 0x83
    const val LOG_RX_DATA = 0x88
    const val TRACE_DATA = 0x89
    const val NEW_ADVERT = 0x8A
    const val CONTROL_DATA = 0x8E
}

object AdvType {
    const val NONE = 0
    const val CHAT = 1
    const val REPEATER = 2
    const val ROOM = 3
    const val SENSOR = 4

    fun role(t: Int): String = when (t) {
        CHAT -> "companion"
        REPEATER -> "repeater"
        ROOM -> "room"
        SENSOR -> "sensor"
        else -> "unknown"
    }
}

/** Builders for command frames sent to the radio. */
object Commands {
    /** Protocol version this app understands; sent in DEVICE_QUERY. */
    const val APP_TARGET_VER = 3

    fun deviceQuery(): ByteArray = byteArrayOf(Cmd.DEVICE_QUERY.toByte(), APP_TARGET_VER.toByte())

    fun appStart(appName: String): ByteArray {
        val name = appName.toByteArray(Charsets.UTF_8)
        val out = ByteArray(8 + name.size)
        out[0] = Cmd.APP_START.toByte()
        out[1] = 1 // app version; bytes 2..7 reserved
        name.copyInto(out, 8)
        return out
    }

    fun getContacts(): ByteArray = byteArrayOf(Cmd.GET_CONTACTS.toByte())

    fun setDeviceTime(epochSeconds: Long): ByteArray {
        val out = ByteArray(5)
        out[0] = Cmd.SET_DEVICE_TIME.toByte()
        putU32le(out, 1, epochSeconds)
        return out
    }

    fun getBattery(): ByteArray = byteArrayOf(Cmd.GET_BATT_AND_STORAGE.toByte())

    /**
     * Zero-hop "node discover" request. Every repeater in direct radio range that runs
     * discover-capable firmware answers with its public key and the SNR it heard us at.
     * Repeaters rate-limit these to 4 per 2 minutes (simple_repeater discover_limiter).
     *
     * Payload: [0x80 | prefixOnly, typeFilter, tag(4 LE), since(4 LE, optional)]
     */
    fun discoverRepeaters(tag: Long, prefixOnly: Boolean = false): ByteArray {
        val out = ByteArray(1 + 6)
        out[0] = Cmd.SEND_CONTROL_DATA.toByte()
        out[1] = (Control.NODE_DISCOVER_REQ or (if (prefixOnly) 1 else 0)).toByte()
        out[2] = (1 shl AdvType.REPEATER).toByte()
        putU32le(out, 3, tag)
        return out
    }
}

object Control {
    const val NODE_DISCOVER_REQ = 0x80
    const val NODE_DISCOVER_RESP = 0x90
}

/** Parsed frames received from the radio. */
sealed class Frame {
    data object Ok : Frame()
    data class Err(val code: Int) : Frame()
    data class DeviceInfo(
        val fwVerCode: Int,
        val buildDate: String,
        val manufacturer: String,
        val fwVersion: String,
    ) : Frame()

    data class SelfInfo(
        val advType: Int,
        val txPowerDbm: Int,
        val maxTxPowerDbm: Int,
        val publicKey: ByteArray,
        val lat: Double,
        val lon: Double,
        val freqMhz: Double,
        val bwKhz: Double,
        val sf: Int,
        val cr: Int,
        val name: String,
    ) : Frame()

    data class ContactsStart(val count: Long) : Frame()
    data class Contact(
        val publicKey: ByteArray,
        val type: Int,
        val name: String,
        val lat: Double,
        val lon: Double,
    ) : Frame()

    data class EndOfContacts(val mostRecentLastMod: Long) : Frame()
    data class Battery(val millivolts: Int) : Frame()

    /** PUSH_CODE_LOG_RX_DATA: every packet the radio decoded, with link quality. */
    data class RxLog(val snr: Double, val rssi: Int, val raw: ByteArray) : Frame()

    /** PUSH_CODE_CONTROL_DATA: a zero-hop control packet, e.g. a discover reply. */
    data class ControlData(val snr: Double, val rssi: Int, val pathLen: Int, val payload: ByteArray) : Frame()

    data class NewAdvert(val contact: Contact) : Frame()
    data class Other(val code: Int, val data: ByteArray) : Frame()

    companion object {
        private const val PUB_KEY_SIZE = 32
        private const val MAX_PATH_SIZE = 64

        fun parse(f: ByteArray): Frame {
            if (f.isEmpty()) return Other(-1, f)
            val code = f.u8(0)
            return try {
                when (code) {
                    Resp.OK -> Ok
                    Resp.ERR -> Err(if (f.size > 1) f.u8(1) else -1)
                    Resp.DEVICE_INFO -> DeviceInfo(
                        fwVerCode = f.u8(1),
                        buildDate = f.cString(8, 12),
                        manufacturer = f.cString(20, 40),
                        fwVersion = f.cString(60, 20),
                    )
                    Resp.SELF_INFO -> parseSelfInfo(f)
                    Resp.CONTACTS_START -> ContactsStart(f.u32le(1))
                    Resp.CONTACT -> parseContact(f)
                    Resp.END_OF_CONTACTS -> EndOfContacts(if (f.size >= 5) f.u32le(1) else 0)
                    Resp.BATT_AND_STORAGE -> Battery(f.u8(1) or (f.u8(2) shl 8))
                    Push.LOG_RX_DATA -> RxLog(f.i8(1) / 4.0, f.i8(2), f.copyOfRange(3, f.size))
                    Push.CONTROL_DATA -> ControlData(f.i8(1) / 4.0, f.i8(2), f.u8(3), f.copyOfRange(4, f.size))
                    Push.NEW_ADVERT -> NewAdvert(parseContact(f))
                    else -> Other(code, f)
                }
            } catch (e: IndexOutOfBoundsException) {
                Other(code, f)
            }
        }

        private fun parseSelfInfo(f: ByteArray): SelfInfo {
            var i = 1
            val advType = f.u8(i++)
            val tx = f.i8(i++)
            val maxTx = f.i8(i++)
            val pk = f.copyOfRange(i, i + PUB_KEY_SIZE); i += PUB_KEY_SIZE
            val lat = f.i32le(i) / 1e6; i += 4
            val lon = f.i32le(i) / 1e6; i += 4
            i += 4 // multi_acks, advert_loc_policy, telemetry modes, manual_add_contacts
            val freq = f.u32le(i); i += 4 // MHz * 1000
            val bw = f.u32le(i); i += 4   // kHz * 1000
            val sf = f.u8(i++)
            val cr = f.u8(i++)
            val name = String(f, i, f.size - i, Charsets.UTF_8)
            return SelfInfo(advType, tx, maxTx, pk, lat, lon, freq / 1000.0, bw / 1000.0, sf, cr, name)
        }

        private fun parseContact(f: ByteArray): Contact {
            var i = 1
            val pk = f.copyOfRange(i, i + PUB_KEY_SIZE); i += PUB_KEY_SIZE
            val type = f.u8(i); i += 3 // type, flags, out_path_len
            i += MAX_PATH_SIZE
            val name = f.cString(i, 32); i += 32
            i += 4 // last_advert_timestamp
            val lat = if (f.size >= i + 8) f.i32le(i) / 1e6 else 0.0
            val lon = if (f.size >= i + 8) f.i32le(i + 4) / 1e6 else 0.0
            return Contact(pk, type, name, lat, lon)
        }
    }
}

/** A repeater's answer to [Commands.discoverRepeaters]. */
data class DiscoverReply(
    val tag: Long,
    val nodeType: Int,
    /** Full 32-byte key, or an 8-byte prefix if the request asked for prefixes. */
    val publicKey: ByteArray,
    /** SNR the repeater measured on our request (dB). */
    val snrOut: Double,
    /** SNR we measured on the repeater's reply (dB). */
    val snrBack: Double,
    /** RSSI we measured on the repeater's reply (dBm). */
    val rssi: Int,
) {
    companion object {
        fun from(c: Frame.ControlData): DiscoverReply? {
            val p = c.payload
            if (p.size < 6 + 8) return null
            if ((p.u8(0) and 0xF0) != Control.NODE_DISCOVER_RESP) return null
            return DiscoverReply(
                tag = p.u32le(2),
                nodeType = p.u8(0) and 0x0F,
                publicKey = p.copyOfRange(6, p.size),
                snrOut = p.i8(1) / 4.0,
                snrBack = c.snr,
                rssi = c.rssi,
            )
        }
    }
}
