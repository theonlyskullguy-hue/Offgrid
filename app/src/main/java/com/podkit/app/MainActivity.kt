@file:Suppress("DEPRECATION", "MissingPermission")
package com.podkit.app

import android.Manifest.permission.*
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.Intent
import android.media.MediaPlayer
import android.media.audiofx.BassBoost
import android.media.audiofx.Virtualizer
import android.net.Uri
import android.os.*
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*

class MainActivity : ComponentActivity() {
    private var pods by mutableStateOf<Pods?>(null)
    private var status by mutableStateOf("Open the case lid near your phone")
    private var track by mutableStateOf("No song chosen")
    private var playing by mutableStateOf(false)
    private var surround by mutableFloatStateOf(0.7f)
    private var bass by mutableFloatStateOf(0.2f)
    private var player: MediaPlayer? = null
    private var virtualizer: Virtualizer? = null
    private var boost: BassBoost? = null
    private var scanner: BluetoothLeScanner? = null
    private var lastSeen = 0L

    private val permissions = arrayOf(BLUETOOTH_SCAN, BLUETOOTH_CONNECT, ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION)
    private val ask = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { scan() }
    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(::load) }

    private val callback = object : ScanCallback() {
        override fun onScanResult(type: Int, result: ScanResult) {
            if (result.rssi < -70) return
            val found = result.scanRecord?.getManufacturerSpecificData(0x004C)?.let(::parsePods) ?: return
            pods = found
            lastSeen = SystemClock.elapsedRealtime()
            status = "Updated just now"
        }
        override fun onScanFailed(errorCode: Int) { status = "Scan failed ($errorCode). Turn Bluetooth off and on" }
    }

    private fun scan() {
        stopScan()
        try {
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter == null || !adapter.isEnabled) { status = "Turn Bluetooth on, then tap Refresh"; return }
            scanner = adapter.bluetoothLeScanner
            val filter = ScanFilter.Builder().setManufacturerData(0x004C, byteArrayOf(0x07, 0x19), byteArrayOf(-1, -1)).build()
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            scanner?.startScan(listOf(filter), settings, callback)
            status = if (SystemClock.elapsedRealtime() - lastSeen < 30000 && pods != null) "Updating..." else "Searching. Open the case lid near your phone"
        } catch (e: SecurityException) { status = "Allow Nearby devices and Location, then tap Refresh" }
    }

    private fun stopScan() {
        try { scanner?.stopScan(callback) } catch (_: Exception) {}
        scanner = null
    }

    private fun load(uri: Uri) {
        releasePlayer()
        val p = MediaPlayer.create(this, uri) ?: run { track = "Could not play that file"; return }
        player = p
        try {
            virtualizer = Virtualizer(0, p.audioSessionId)
            boost = BassBoost(0, p.audioSessionId)
            applyEffects()
            track = "Song loaded"
        } catch (e: Exception) { track = "Song loaded. This phone does not support the effect" }
        p.setOnCompletionListener { playing = false }
        p.start()
        playing = true
    }

    private fun applyEffects() {
        try {
            virtualizer?.let { it.enabled = surround > 0f; if (it.strengthSupported) it.setStrength((surround * 1000).toInt().toShort()) }
            boost?.let { it.enabled = bass > 0f; if (it.strengthSupported) it.setStrength((bass * 1000).toInt().toShort()) }
        } catch (_: Exception) { track = "This phone rejected the effect" }
    }

    private fun toggle() {
        val p = player ?: return
        if (p.isPlaying) p.pause() else p.start()
        playing = p.isPlaying
    }

    private fun releasePlayer() {
        virtualizer?.release(); boost?.release(); player?.release()
        virtualizer = null; boost = null; player = null; playing = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) { Surface(Modifier.fillMaxSize()) { Screen() } }
        }
        if (permissions.any { checkSelfPermission(it) != 0 }) ask.launch(permissions)
    }

    override fun onStart() { super.onStart(); scan() }
    override fun onStop() { stopScan(); super.onStop() }
    override fun onDestroy() { releasePlayer(); super.onDestroy() }

    @Composable
    private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) =
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                content()
            }
        }

    @Composable
    private fun Battery(label: String, level: Int?, charging: Boolean) {
        Text("$label: ${level?.let { "$it%" } ?: "not available"}${if (charging) " (charging)" else ""}")
        LinearProgressIndicator(progress = { (level ?: 0) / 100f }, modifier = Modifier.fillMaxWidth())
    }

    @Composable
    private fun Screen() {
        Column(Modifier.systemBarsPadding().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("PodKit", fontSize = 28.sp, fontWeight = FontWeight.Black)
            Section("Battery") {
                pods?.let {
                    Text(it.model)
                    Battery("Left", it.left, it.leftCharging)
                    Battery("Right", it.right, it.rightCharging)
                    Battery("Case", it.case, it.caseCharging)
                }
                Text(status, color = Color.Gray)
                Button({ ask.launch(permissions) }) { Text("Refresh") }
            }
            Section("Surround player") {
                Text(track, color = Color.Gray)
                Button({ pick.launch(arrayOf("audio/*")) }) { Text("Choose a song") }
                if (player != null) Button({ toggle() }) { Text(if (playing) "Pause" else "Play") }
                Text("Surround ${(surround * 100).toInt()}%")
                Slider(surround, { surround = it; applyEffects() })
                Text("Bass ${(bass * 100).toInt()}%")
                Slider(bass, { bass = it; applyEffects() })
                Text("Affects only songs played here.", color = Color.Gray)
            }
            Section("Noise control") {
                Text("On the ANC model of AirPods 4, press and hold a stem to switch mode. An app cannot do this on unrooted Android 15.")
                OutlinedButton({ startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }) { Text("Bluetooth settings") }
            }
        }
    }
}
