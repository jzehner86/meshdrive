package net.meshdrive.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import net.meshdrive.protocol.AdvType
import net.meshdrive.protocol.Commands
import net.meshdrive.protocol.DiscoverReply
import net.meshdrive.protocol.DriveLog
import net.meshdrive.protocol.Fix
import net.meshdrive.protocol.Frame
import net.meshdrive.protocol.RawPacket
import net.meshdrive.protocol.toHex
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/** What the UI shows while a drive is running. */
data class DriveState(
    val running: Boolean = false,
    val phase: String = "Idle",
    val radioName: String? = null,
    val firmware: String? = null,
    val probesSupported: Boolean = true,
    val fix: Fix? = null,
    val probes: Int = 0,
    val probesOk: Int = 0,
    val lastProbe: String? = null,
    val rxPackets: Int = 0,
    val nodesHeard: Int = 0,
    val logFile: String? = null,
    val error: String? = null,
)

/**
 * Foreground service that owns the radio link, GPS and the log file for one drive.
 * Test loop: every N seconds send a zero-hop repeater discover and record who answered,
 * and the whole time record every packet the radio hears (RX log push) with SNR/RSSI.
 */
class DriveService : Service() {

    companion object {
        private const val TAG = "DriveService"
        private const val CHANNEL_ID = "drive"
        private const val NOTIF_ID = 1
        private const val ACTION_START = "net.meshdrive.START"
        private const val ACTION_STOP = "net.meshdrive.STOP"
        private const val ACTION_MARK = "net.meshdrive.MARK"
        private const val EXTRA_TEXT = "text"
        private const val GPS_LINE_EVERY_MS = 5_000L   // GUESS, from the log format draft
        private const val GPS_LINE_EVERY_M = 50f       // GUESS, from the log format draft
        private const val GPS_LOST_AFTER_MS = 15_000L

        private val _state = MutableStateFlow(DriveState())
        val state: StateFlow<DriveState> = _state

        fun start(ctx: Context) =
            ContextCompat.startForegroundService(ctx, Intent(ctx, DriveService::class.java).setAction(ACTION_START))

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, DriveService::class.java).setAction(ACTION_STOP))
        }

        fun mark(ctx: Context, text: String) {
            ctx.startService(Intent(ctx, DriveService::class.java).setAction(ACTION_MARK).putExtra(EXTRA_TEXT, text))
        }

        /**
         * Drive logs live in internal app-private storage (/data/data/<pkg>/files/drives), which
         * no other app can read on any Android version. Logs written by v0.1.x to the
         * app-specific external directory are moved here the first time this runs.
         */
        fun logDir(ctx: Context): File {
            val dir = File(ctx.filesDir, "drives").apply { mkdirs() }
            ctx.getExternalFilesDir(null)?.let { File(it, "drives") }?.listFiles()?.forEach { old ->
                val dest = File(dir, old.name)
                if (!dest.exists() && !old.renameTo(dest)) {
                    try { old.copyTo(dest); old.delete() } catch (_: Exception) {}
                }
            }
            return dir
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var settings: Settings
    private lateinit var link: BleLink
    private var mainJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    // Log file
    private var writer: BufferedWriter? = null
    private val writeLock = Any()

    // Radio info
    private var deviceInfo: Frame.DeviceInfo? = null
    private var selfInfo: Frame.SelfInfo? = null
    private val contacts = ConcurrentHashMap<String, DriveLog.NodeInfo>()
    private val heardIds = ConcurrentHashMap.newKeySet<String>()

    // Probe in flight
    @Volatile private var pendingTag: Long? = null
    private val replies = mutableListOf<DiscoverReply>()

    // GPS
    @Volatile private var lastFix: Fix? = null
    private var lastGpsLineFix: Location? = null
    private var lastGpsLineAt = 0L
    @Volatile private var gpsLost = false
    private val fused by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.locations.forEach { onLocation(it) }
        }
    }

    private val lookup = DriveLog.NodeLookup { id ->
        contacts[id] ?: run {
            // Short hashes can collide in a busy mesh; only name a node when the match is unique.
            val matches = contacts.entries.filter { it.key.startsWith(id) }
            if (matches.size == 1) matches[0].value else null
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        link = BleLink(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                goForeground("Starting…")
                if (mainJob == null) begin()
            }
            ACTION_STOP -> finish("user")
            ACTION_MARK -> {
                val text = intent.getStringExtra(EXTRA_TEXT) ?: "mark"
                writeLine(DriveLog.mark(System.currentTimeMillis(), lastFix, text))
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (mainJob != null) finish("service_destroyed")
        scope.cancel()
        super.onDestroy()
    }

    // ---- lifecycle ----

    @SuppressLint("MissingPermission", "WakelockTimeout")
    private fun begin() {
        val address = settings.deviceAddress
        if (address == null) {
            _state.value = DriveState(error = "Pick your radio first")
            stopSelf()
            return
        }
        _state.value = DriveState(running = true, phase = "Connecting to radio")
        heardIds.clear()
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "meshdrive:drive").apply { acquire(12 * 60 * 60 * 1000L) }

        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1_000L)
            .setMinUpdateIntervalMillis(1_000L)
            .build()
        try {
            fused.requestLocationUpdates(req, locationCallback, Looper.getMainLooper())
        } catch (e: SecurityException) {
            _state.update { it.copy(error = "Location permission missing") }
        }

        scope.launch { link.frames.collect { handleFrame(Frame.parse(it)) } }
        scope.launch { gpsWatchdog() }
        mainJob = scope.launch { runDrive(address) }
    }

    private fun finish(reason: String) {
        val job = mainJob ?: run { stopSelf(); return }
        mainJob = null
        job.cancel()
        fused.removeLocationUpdates(locationCallback)
        link.close()
        writeLine(DriveLog.end(System.currentTimeMillis(), reason))
        synchronized(writeLock) {
            try { writer?.close() } catch (_: Exception) {}
            writer = null
        }
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        _state.update { it.copy(running = false, phase = "Stopped") }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    @SuppressLint("MissingPermission")
    private suspend fun runDrive(address: String) {
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            _state.update { it.copy(error = "Bad radio address $address") }
            return
        }
        var attempt = 0
        while (scope.isActive) {
            attempt++
            setPhase(if (attempt == 1) "Connecting to radio" else "Reconnecting to radio (try $attempt)")
            if (!adapter.isEnabled) {
                setPhase("Bluetooth is off")
                delay(5_000)
                continue
            }
            if (!link.connect(device)) {
                delay(5_000)
                continue
            }
            if (!handshake()) {
                link.close()
                delay(5_000)
                continue
            }
            attempt = 0
            if (writer == null) openLog() else writeStatus("ble_connected")
            setPhase("Testing")

            coroutineScope {
                val probes = if (settings.probesEnabled && _state.value.probesSupported) launch { probeLoop() } else null
                link.state.first { it == BleLink.State.DISCONNECTED }
                probes?.cancel()
            }
            writeStatus("ble_disconnected")
        }
    }

    /** Sends [cmd] and waits for the first frame that satisfies [match]. */
    private suspend fun request(cmd: ByteArray, timeoutMs: Long, match: (Frame) -> Boolean): Frame? = coroutineScope {
        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            link.frames.first { match(Frame.parse(it)) }.let { Frame.parse(it) }
        }
        if (!link.send(cmd)) {
            waiter.cancel()
            return@coroutineScope null
        }
        val f = withTimeoutOrNull(timeoutMs) { waiter.await() }
        if (f == null) waiter.cancel()
        f
    }

    private suspend fun handshake(): Boolean {
        setPhase("Reading radio info")
        val info = request(Commands.deviceQuery(), 5_000) { it is Frame.DeviceInfo } as? Frame.DeviceInfo
            ?: return false.also { Log.w(TAG, "no DEVICE_INFO") }
        val self = request(Commands.appStart("MeshDrive"), 5_000) { it is Frame.SelfInfo } as? Frame.SelfInfo
            ?: return false.also { Log.w(TAG, "no SELF_INFO") }
        deviceInfo = info
        selfInfo = self
        request(Commands.setDeviceTime(System.currentTimeMillis() / 1000), 3_000) { it is Frame.Ok || it is Frame.Err }
        setPhase("Loading contacts")
        request(Commands.getContacts(), 30_000) { it is Frame.EndOfContacts }
        val supported = info.fwVerCode >= 8 // CMD_SEND_CONTROL_DATA arrived in protocol v8
        _state.update {
            it.copy(
                radioName = self.name,
                firmware = "${info.fwVersion} (${info.manufacturer})",
                probesSupported = supported,
                error = if (supported) null else "Radio firmware too old for discover probes; logging heard packets only",
            )
        }
        return true
    }

    // ---- tests ----

    private suspend fun probeLoop() {
        val window = settings.probeWindowMs
        val intervalMs = settings.probeIntervalS * 1000L
        while (scope.isActive) {
            val started = System.currentTimeMillis()
            val tag = Random.nextLong(1, 0xFFFF_FFFFL)
            val fix = lastFix
            synchronized(replies) { replies.clear() }
            pendingTag = tag
            val ack = request(Commands.discoverRepeaters(tag), 5_000) { it is Frame.Ok || it is Frame.Err }
            val line = when (ack) {
                is Frame.Ok -> {
                    delay(window)
                    pendingTag = null
                    val got = synchronized(replies) { replies.toList() }
                    _state.update {
                        val best = got.maxOfOrNull { r -> minOf(r.snrOut, r.snrBack) }
                        it.copy(
                            probes = it.probes + 1,
                            probesOk = it.probesOk + if (got.isNotEmpty()) 1 else 0,
                            lastProbe = if (got.isEmpty()) "No repeater answered"
                            else "${got.size} repeater(s), best SNR ${"%.1f".format(best)} dB",
                        )
                    }
                    DriveLog.probe(started, fix, tag, window, got, lookup)
                }
                is Frame.Err -> {
                    pendingTag = null
                    _state.update { it.copy(lastProbe = "Radio refused probe (error ${ack.code})") }
                    DriveLog.probe(started, fix, tag, window, emptyList(), lookup, err = "busy")
                }
                else -> {
                    pendingTag = null
                    DriveLog.probe(started, fix, tag, window, emptyList(), lookup, err = "no_radio")
                }
            }
            writeLine(line)
            updateNotification()
            val wait = intervalMs - (System.currentTimeMillis() - started)
            if (wait > 0) delay(wait)
        }
    }

    private fun handleFrame(f: Frame) {
        when (f) {
            is Frame.RxLog -> {
                val now = System.currentTimeMillis()
                writeLine(DriveLog.rx(now, lastFix, f, lookup))
                RawPacket.parse(f.raw)?.via?.let { heardIds.add(it) }
                RawPacket.parse(f.raw)?.advert?.let { adv ->
                    remember(adv.publicKey.toHex(), DriveLog.NodeInfo(adv.name, AdvType.role(adv.nodeType), adv.lat, adv.lon), "advert")
                }
                _state.update { it.copy(rxPackets = it.rxPackets + 1, nodesHeard = heardIds.size) }
            }
            is Frame.ControlData -> {
                val r = DiscoverReply.from(f) ?: return
                if (r.tag == pendingTag) {
                    synchronized(replies) {
                        if (replies.none { it.publicKey.contentEquals(r.publicKey) }) replies.add(r)
                    }
                    heardIds.add(r.publicKey.toHex(0, 1))
                }
            }
            is Frame.Contact -> remember(f.publicKey.toHex(), DriveLog.NodeInfo(f.name, AdvType.role(f.type), f.lat, f.lon), "contacts")
            is Frame.NewAdvert -> remember(
                f.contact.publicKey.toHex(),
                DriveLog.NodeInfo(f.contact.name, AdvType.role(f.contact.type), f.contact.lat, f.contact.lon),
                "advert",
            )
            else -> Unit
        }
    }

    /** Positions already written to the log, so each node's position is logged once. */
    private val loggedPositions = ConcurrentHashMap<String, Pair<Double, Double>>()

    /**
     * Updates the node table, keeping a known position when the new info has none, and logs a
     * node line when we learn a repeater/room/sensor position (companions are people: not logged).
     */
    private fun remember(key: String, info: DriveLog.NodeInfo, source: String) {
        val old = contacts[key]
        val merged = if (!info.hasPosition && old?.hasPosition == true) info.copy(lat = old.lat, lon = old.lon) else info
        contacts[key] = merged.copy(name = merged.name?.takeIf { it.isNotBlank() } ?: old?.name)
        if (writer != null) logNode(key, contacts[key]!!, source)
    }

    private fun logNode(key: String, info: DriveLog.NodeInfo, source: String) {
        if (!info.hasPosition || info.role == AdvType.role(AdvType.CHAT)) return
        val pos = info.lat!! to info.lon!!
        if (loggedPositions[key] == pos) return
        loggedPositions[key] = pos
        writeLine(DriveLog.node(System.currentTimeMillis(), key, info, source))
    }

    // ---- GPS ----

    private fun onLocation(loc: Location) {
        val fix = Fix(
            timeMillis = loc.time,
            lat = loc.latitude,
            lon = loc.longitude,
            accuracyM = if (loc.hasAccuracy()) loc.accuracy.toDouble() else null,
            altitudeM = if (loc.hasAltitude()) loc.altitude else null,
            speedMps = if (loc.hasSpeed()) loc.speed.toDouble() else null,
            bearingDeg = if (loc.hasBearing()) loc.bearing.toDouble() else null,
        )
        lastFix = fix
        _state.update { it.copy(fix = fix) }
        if (gpsLost) {
            gpsLost = false
            writeStatus("gps_ok")
        }
        val prev = lastGpsLineFix
        val due = prev == null || fix.timeMillis - lastGpsLineAt >= GPS_LINE_EVERY_MS || prev.distanceTo(loc) >= GPS_LINE_EVERY_M
        if (due && writer != null) {
            writeLine(DriveLog.gps(fix))
            lastGpsLineFix = loc
            lastGpsLineAt = fix.timeMillis
        }
    }

    private suspend fun gpsWatchdog() {
        while (scope.isActive) {
            delay(5_000)
            val f = lastFix
            if (!gpsLost && writer != null && (f == null || System.currentTimeMillis() - f.timeMillis > GPS_LOST_AFTER_MS)) {
                gpsLost = true
                writeStatus("gps_lost")
            }
        }
    }

    // ---- log file ----

    private fun openLog() {
        val now = System.currentTimeMillis()
        val sessionId = (1..6).map { "abcdefghijkmnpqrstuvwxyz23456789"[Random.nextInt(32)] }.joinToString("")
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now))
        val file = File(logDir(this), "meshdrive_${stamp}_$sessionId.jsonl")
        synchronized(writeLock) {
            writer = BufferedWriter(FileWriter(file, true))
        }
        writeLine(
            DriveLog.session(
                nowMillis = now,
                sessionId = sessionId,
                appVersion = BuildConfig.VERSION_NAME,
                device = deviceInfo,
                self = selfInfo,
                probeIntervalS = if (settings.probesEnabled && _state.value.probesSupported) settings.probeIntervalS else null,
                vehicle = settings.vehicle,
                notes = "",
            )
        )
        writeStatus("ble_connected")
        // Contacts were loaded from the radio before the log opened: write their positions now.
        contacts.forEach { (key, info) -> logNode(key, info, "contacts") }
        lastFix?.let { writeLine(DriveLog.gps(it)) }
        _state.update { it.copy(logFile = file.name) }
    }

    private fun writeStatus(event: String) = writeLine(DriveLog.status(System.currentTimeMillis(), lastFix, event))

    private fun writeLine(line: String) {
        synchronized(writeLock) {
            val w = writer ?: return
            try {
                w.write(line)
                w.write("\n")
                w.flush() // a crash or dead battery loses at most this line
            } catch (e: Exception) {
                Log.e(TAG, "log write failed", e)
                _state.update { it.copy(error = "Could not write log: ${e.message}") }
            }
        }
    }

    // ---- notification ----

    private fun setPhase(p: String) {
        _state.update { it.copy(phase = p) }
        updateNotification()
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Drive test", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, DriveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("MeshDrive test running")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .build()
    }

    private fun goForeground(text: String) {
        val types = if (Build.VERSION.SDK_INT >= 29) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else 0
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(text), types)
    }

    @SuppressLint("MissingPermission")
    private fun updateNotification() {
        val s = _state.value
        if (!s.running) return
        val text = buildString {
            append(s.phase)
            if (s.probes > 0) append(" · ${s.probesOk}/${s.probes} probes answered")
            append(" · ${s.rxPackets} packets heard")
        }
        try {
            NotificationManagerCompat.from(this).notify(NOTIF_ID, buildNotification(text))
        } catch (_: SecurityException) {
        }
    }
}
