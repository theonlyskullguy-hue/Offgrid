package com.offgrid.app

import android.Manifest.permission.*
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.*
import androidx.activity.*
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import java.text.DateFormat
import java.util.Date

private val Green = Color(0xFF3DF5A0)
private val colors = darkColorScheme(primary = Green, onPrimary = Color.Black, background = Color(0xFF0B0F0E),
    surface = Color(0xFF151C1A), secondaryContainer = Color(0xFF1F3A2E))

class MainActivity : ComponentActivity() {
    private val hub get() = (application as App).hub
    private val ask = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r.values.all { it }) hub.startBluetooth() else hub.status("Some permissions denied. Allow them in Android Settings")
    }
    private val launch = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { hub.startBluetooth() }

    private fun permissions() = when {
        Build.VERSION.SDK_INT >= 33 -> arrayOf(BLUETOOTH_SCAN, BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, NEARBY_WIFI_DEVICES)
        Build.VERSION.SDK_INT >= 31 -> arrayOf(BLUETOOTH_SCAN, BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION)
        else -> arrayOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ask.launch(permissions())
        setContent { MaterialTheme(colorScheme = colors) { Surface(Modifier.fillMaxSize()) { Root() } } }
    }

    private fun visible() {
        try {
            launch.launch(Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300))
        } catch (e: Exception) { ask.launch(permissions()) }
    }

    @Composable
    private fun Root() {
        val ui by hub.state.collectAsState()
        var tab by remember { mutableIntStateOf(0) }
        var open by remember { mutableStateOf<String?>(null) }
        BackHandler(open != null) { open = null }
        Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(16.dp)) {
            Text("OFFGRID", color = Green, fontSize = 24.sp, fontWeight = FontWeight.Black)
            Text("${ui.links.size} link(s) · ${ui.status}", fontSize = 12.sp, color = Color.Gray)
            val peer = ui.contacts.find { it.id == open }
            if (peer != null) Chat(ui, peer) { open = null } else {
                TabRow(tab) {
                    listOf("Chats", "Nearby", "Me").forEachIndexed { i, t -> Tab(tab == i, { tab = i }, text = { Text(t) }) }
                }
                when (tab) {
                    0 -> Chats(ui) { open = it }
                    1 -> Nearby(ui)
                    else -> Me(ui)
                }
            }
        }
    }

    @Composable
    private fun Item(title: String, sub: String, onClick: () -> Unit) =
        Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable(onClick = onClick)) {
            Column(Modifier.padding(14.dp)) { Text(title, fontWeight = FontWeight.Bold); Text(sub, fontSize = 12.sp, color = Color.Gray, maxLines = 1) }
        }

    @Composable
    private fun Chats(ui: Ui, open: (String) -> Unit) {
        if (ui.contacts.isEmpty()) Text("No contacts yet. Connect to a phone in Nearby.", Modifier.padding(top = 24.dp))
        LazyColumn { items(ui.contacts) { c ->
            Item(c.name, ui.messages.lastOrNull { it.peer == c.id }?.text ?: "ID ${c.id}") { open(c.id) }
        } }
    }

    @Composable
    private fun Nearby(ui: Ui) {
        LazyColumn {
            item {
                Button({ if (hub.bluetoothOn) visible() else launch.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }, Modifier.fillMaxWidth()) {
                    Text("Turn on / make me visible")
                }
                Button({ ask.launch(permissions()); hub.scanBluetooth() }, Modifier.fillMaxWidth()) { Text("Scan Bluetooth") }
                Button({ hub.scanWifi() }, Modifier.fillMaxWidth()) { Text("Scan Wi-Fi Direct") }
                OutlinedButton({ hub.disconnectAll() }, Modifier.fillMaxWidth()) { Text("Disconnect all") }
                ui.links.forEach { Text("● $it", color = Green) }
            }
            items(ui.bt) { d -> Item(d.name, "Bluetooth · ${d.address}") { hub.connectBluetooth(d) } }
            items(ui.wifi) { d -> Item(d.name, "Wi-Fi Direct · ${d.address}") { hub.connectWifi(d) } }
        }
    }

    @Composable
    private fun Me(ui: Ui) {
        var name by remember(ui.name) { mutableStateOf(ui.name) }
        Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(name, { name = it.take(32) }, label = { Text("Display name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Button({ hub.rename(name.trim()) }, enabled = name.isNotBlank()) { Text("Save name") }
            Text("Your safety ID: ${ui.id}\nCompare IDs in person to be sure who you are talking to.")
        }
    }

    @Composable
    private fun ColumnScope.Chat(ui: Ui, peer: Contact, back: () -> Unit) {
        var text by remember(peer.id) { mutableStateOf("") }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(back) { Text("Back") }
            Column(Modifier.weight(1f)) { Text(peer.name, fontWeight = FontWeight.Bold); Text(peer.id, fontSize = 11.sp, color = Color.Gray) }
            TextButton({ hub.clearChat(peer.id) }) { Text("Clear") }
        }
        val list = ui.messages.filter { it.peer == peer.id }.asReversed()
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), reverseLayout = true) {
            items(list) { m ->
                Box(Modifier.fillMaxWidth().padding(vertical = 3.dp), if (m.mine) Alignment.CenterEnd else Alignment.CenterStart) {
                    Card(colors = CardDefaults.cardColors(containerColor = if (m.mine) colors.secondaryContainer else colors.surface),
                        modifier = Modifier.widthIn(max = 280.dp)) {
                        Column(Modifier.padding(10.dp)) {
                            Text(m.text)
                            val s = if (!m.mine) "" else if (m.delivered) " · Delivered" else " · Saved, waiting"
                            Text(DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(m.time)) + s, fontSize = 10.sp, color = Color.Gray)
                        }
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(text, { text = it.take(4000) }, Modifier.weight(1f), placeholder = { Text("Encrypted message") }, maxLines = 4)
            Button({ hub.send(peer.id, text.trim()); text = "" }, enabled = text.isNotBlank()) { Text("Send") }
        }
    }
}
