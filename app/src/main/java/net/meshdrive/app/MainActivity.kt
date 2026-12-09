package net.meshdrive.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelUuid
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import net.meshdrive.protocol.cleanText

class MainActivity : ComponentActivity() {

    private lateinit var settings: Settings
    private val found = mutableStateListOf<Pair<String, String>>() // address to name
    private var scanning by mutableStateOf(false)
    private var permissionsOk by mutableStateOf(false)

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permissionsOk = hasPermissions()
    }

    private fun neededPermissions(): Array<String> {
        val list = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 31) {
            list += Manifest.permission.BLUETOOTH_SCAN
            list += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= 33) list += Manifest.permission.POST_NOTIFICATIONS
        return list.toTypedArray()
    }

    private fun hasPermissions(): Boolean = neededPermissions()
        .filter { it != Manifest.permission.POST_NOTIFICATIONS } // nice to have, not required
        .all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        permissionsOk = hasPermissions()
        if (!permissionsOk) permLauncher.launch(neededPermissions())
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) { Screen() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        permissionsOk = hasPermissions()
    }

    // ---- radio picker ----

    @SuppressLint("MissingPermission")
    private fun loadBonded() {
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter ?: return
        adapter.bondedDevices?.forEach { d -> addFound(d.address, d.name ?: d.address) }
    }

    private fun addFound(address: String, name: String) {
        // Names come from whatever BLE device is advertising nearby: treat them as untrusted.
        if (found.none { it.first == address }) found.add(address to cleanText(name, 48))
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName ?: result.device.name ?: return
            val nus = result.scanRecord?.serviceUuids?.contains(ParcelUuid(BleLink.NUS_SERVICE)) == true
            if (nus || name.contains("MeshCore", ignoreCase = true) || name.contains("ThinkNode", ignoreCase = true)) {
                addFound(result.device.address, "$name (${result.rssi} dBm)")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun scan() {
        val scanner = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter?.bluetoothLeScanner ?: return
        loadBonded()
        scanning = true
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCallback)
        window.decorView.postDelayed({
            try { scanner.stopScan(scanCallback) } catch (_: Exception) {}
            scanning = false
        }, 10_000)
    }

    // ---- logs ----

    private fun logFiles(): List<File> =
        DriveService.logDir(this).listFiles { f -> f.name.endsWith(".jsonl") }?.sortedByDescending { it.name } ?: emptyList()

    private fun share(files: List<File>) {
        if (files.isEmpty()) return
        val uris = ArrayList(files.map { FileProvider.getUriForFile(this, "$packageName.files", it) })
        val send = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        }
        send.type = "application/json"
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Share drive logs"))
    }

    // ---- UI ----

    @Composable
    private fun Screen() {
        val st by DriveService.state.collectAsStateWithLifecycle()
        var deviceName by remember { mutableStateOf(settings.deviceName) }
        var interval by remember { mutableStateOf(settings.probeIntervalS.toString()) }
        var probesOn by remember { mutableStateOf(settings.probesEnabled) }
        var vehicle by remember { mutableStateOf(settings.vehicle) }
        var markText by remember { mutableStateOf("") }
        var logsVersion by remember { mutableStateOf(0) }

        Column(
            Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("MeshDrive", style = MaterialTheme.typography.headlineMedium)

            if (!permissionsOk) {
                Card {
                    Column(Modifier.padding(12.dp)) {
                        Text("MeshDrive needs Bluetooth and precise location to run tests.")
                        Button(onClick = { permLauncher.launch(neededPermissions()) }) { Text("Grant permissions") }
                    }
                }
            }

            // Status
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(st.phase, fontWeight = FontWeight.Bold)
                    st.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    st.radioName?.let { Text("Radio: $it") }
                    st.firmware?.let { Text("Firmware: $it") }
                    val fix = st.fix
                    Text(
                        if (fix == null) "GPS: waiting for fix"
                        else "GPS: %.5f, %.5f ±%.0f m".format(fix.lat, fix.lon, fix.accuracyM ?: 0.0)
                    )
                    if (st.running) {
                        Text("Probes: ${st.probesOk} answered of ${st.probes}")
                        st.lastProbe?.let { Text("Last probe: $it") }
                        Text("Packets heard: ${st.rxPackets} from ${st.nodesHeard} nearby nodes")
                        st.logFile?.let { Text("Log: $it", style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }

            if (st.running) {
                Button(onClick = { DriveService.stop(this@MainActivity); logsVersion++ }, Modifier.fillMaxWidth()) {
                    Text("Stop drive")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(markText, { markText = it }, label = { Text("Note for this spot") }, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(onClick = {
                        DriveService.mark(this@MainActivity, markText.ifBlank { "mark" })
                        markText = ""
                    }) { Text("Mark") }
                }
            } else {
                Button(
                    onClick = {
                        settings.probeIntervalS = interval.toIntOrNull() ?: 60
                        interval = settings.probeIntervalS.toString()
                        settings.probesEnabled = probesOn
                        settings.vehicle = vehicle
                        DriveService.start(this@MainActivity)
                    },
                    enabled = permissionsOk && deviceName != null,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Start drive") }

                HorizontalDivider()
                Text("Radio", style = MaterialTheme.typography.titleMedium)
                Text(deviceName?.let { "Selected: $it" } ?: "No radio selected")
                Text(
                    "Close the MeshCore app first: the radio talks to one phone app at a time.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedButton(onClick = { scan() }, enabled = permissionsOk && !scanning) {
                    Text(if (scanning) "Searching…" else "Find my radio")
                }
                found.forEach { (address, name) ->
                    Text(
                        "$name  ·  $address",
                        Modifier.fillMaxWidth().clickable {
                            settings.deviceAddress = address
                            settings.deviceName = name
                            deviceName = name
                        }.padding(vertical = 8.dp),
                    )
                }

                HorizontalDivider()
                Text("Test settings", style = MaterialTheme.typography.titleMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Discover probes", Modifier.weight(1f))
                    Switch(probesOn, { probesOn = it })
                }
                OutlinedTextField(
                    interval, { interval = it.filter(Char::isDigit) },
                    label = { Text("Seconds between probes (min ${Settings.MIN_PROBE_INTERVAL_S})") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    enabled = probesOn,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    vehicle, { vehicle = it },
                    label = { Text("Antenna setup (e.g. roof mag-mount)") },
                    modifier = Modifier.fillMaxWidth(),
                )

                HorizontalDivider()
                val files = remember(logsVersion, st.running) { logFiles() }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Drive logs (${files.size})", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = { share(files) }, enabled = files.isNotEmpty()) { Text("Share all") }
                }
                files.take(20).forEach { f ->
                    Text(
                        "${f.name}  ·  ${f.length() / 1024} KB",
                        Modifier.fillMaxWidth().clickable { share(listOf(f)) }.padding(vertical = 6.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}
