@file:SuppressLint("MissingPermission")
package com.offgrid.app

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.*
import android.content.*
import android.net.wifi.p2p.*
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.*
import java.io.*
import java.net.*
import java.util.UUID
import java.util.concurrent.*

class App : Application() { val hub by lazy { Hub(this) } }

data class Device(val name: String, val address: String)
data class Ui(
    val name: String = "", val id: String = "", val status: String = "Ready",
    val contacts: List<Contact> = emptyList(), val messages: List<Msg> = emptyList(),
    val links: List<String> = emptyList(), val bt: List<Device> = emptyList(), val wifi: List<Device> = emptyList()
)

private fun ByteArray.b64() = Base64.encodeToString(this, Base64.NO_WRAP)
private fun String.unb64() = Base64.decode(this, Base64.NO_WRAP)

class Hub(private val ctx: Context) {
    private val uuid = UUID.fromString("6f1f9a52-2d0e-4c55-9d55-0ff6c1d0a001")
    private val port = 8988
    private val prefs = ctx.getSharedPreferences("offgrid", Context.MODE_PRIVATE)
    private val file = File(ctx.filesDir, "data.json")
    private val exec = Executors.newSingleThreadScheduledExecutor()
    private val io = Executors.newCachedThreadPool()
    val state = MutableStateFlow(Ui())

    private val node: Node
    private val linkNames = ConcurrentHashMap<Closeable, String>()
    private val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter
    private val p2p = ctx.getSystemService(WifiP2pManager::class.java)
    private val channel = p2p?.initialize(ctx, ctx.mainLooper, null)
    @Volatile private var btServer: BluetoothServerSocket? = null
    @Volatile private var tcpServer: ServerSocket? = null
    @Volatile private var dialing = false

    init {
        val me = prefs.getString("priv", null)?.let { Identity.load(it.unb64(), prefs.getString("pub", "")!!.unb64()) }
            ?: Identity.create().also { prefs.edit().putString("priv", it.priv.encoded.b64()).putString("pub", it.pub.b64()).apply() }
        node = Node(me, prefs.getString("name", null) ?: android.os.Build.MODEL.take(32))
        load()
        publish()
        register()
        exec.scheduleWithFixedDelay({ node.hello(); publish() }, 20, 20, TimeUnit.SECONDS)
    }

    private fun load() {
        if (!file.exists()) return
        try {
            val j = JSONObject(file.readText())
            fun each(key: String, f: (JSONObject) -> Unit) { val a = j.getJSONArray(key); for (i in 0 until a.length()) f(a.getJSONObject(i)) }
            each("contacts") { node.contacts[it.getString("id")] = Contact(it.getString("id"), it.getString("name"), it.getString("pub").unb64()) }
            each("messages") { node.messages.add(Msg(it.getString("id"), it.getString("peer"), it.getString("text"), it.getLong("time"), it.getBoolean("mine"), it.getBoolean("delivered"))) }
            each("carry") { node.restore(Packet.decode(it.getString("p").unb64())) }
        } catch (e: Exception) { status("Could not read saved data: ${e.message}") }
    }

    private fun save() {
        val j = JSONObject()
        j.put("contacts", JSONArray(node.contacts.values.map { JSONObject().put("id", it.id).put("name", it.name).put("pub", it.pub.b64()) }))
        j.put("messages", JSONArray(node.messages.map { JSONObject().put("id", it.id).put("peer", it.peer).put("text", it.text).put("time", it.time).put("mine", it.mine).put("delivered", it.delivered) }))
        j.put("carry", JSONArray(node.carry.values.map { JSONObject().put("p", it.encode().b64()) }))
        val tmp = File(ctx.filesDir, "data.tmp")
        tmp.writeText(j.toString()); tmp.renameTo(file)
    }

    private fun publish() {
        state.value = state.value.copy(name = node.name, id = node.me.id, contacts = node.contacts.values.toList(),
            messages = node.messages.toList(), links = linkNames.values.toList())
    }
    private fun changed() { save(); publish() }
    fun status(s: String) { exec.execute { state.value = state.value.copy(status = s) } }

    fun send(peer: String, text: String) = exec.execute { node.send(peer, text); changed() }
    fun rename(n: String) = exec.execute { node.name = n.take(32); prefs.edit().putString("name", node.name).apply(); node.hello(); publish() }
    fun clearChat(peer: String) = exec.execute { node.messages.removeAll { it.peer == peer }; node.carry.values.removeAll { it.from == node.me.id && it.to == peer }; changed() }

    private fun attach(sock: Closeable, input: InputStream, output: OutputStream, label: String) {
        val writer = Executors.newSingleThreadExecutor()
        val out = DataOutputStream(BufferedOutputStream(output))
        linkNames[sock] = label
        exec.execute {
            node.addLink(sock) { b ->
                if (!writer.isShutdown) writer.execute {
                    try { out.writeInt(b.size); out.write(b); out.flush() } catch (_: IOException) { try { sock.close() } catch (_: IOException) {} }
                }
            }
            state.value = state.value.copy(status = "Connected: $label"); publish()
        }
        io.execute {
            try {
                val d = DataInputStream(BufferedInputStream(input))
                while (true) {
                    val n = d.readInt()
                    if (n !in 1..100000) break
                    val b = ByteArray(n); d.readFully(b)
                    exec.execute { node.receive(sock, b); changed() }
                }
            } catch (_: IOException) {
            } finally {
                try { sock.close() } catch (_: IOException) {}
                writer.shutdown(); linkNames.remove(sock)
                exec.execute { node.removeLink(sock); state.value = state.value.copy(status = "Disconnected: $label"); publish() }
            }
        }
    }

    fun disconnectAll() {
        linkNames.keys.forEach { try { it.close() } catch (_: IOException) {} }
        p2p?.removeGroup(channel ?: return, null)
    }

    /* Bluetooth */
    val bluetoothOn get() = adapter?.isEnabled == true

    fun startBluetooth() {
        val a = adapter ?: return status("This phone has no Bluetooth")
        if (!a.isEnabled || btServer != null) return
        io.execute {
            try {
                val server = a.listenUsingInsecureRfcommWithServiceRecord("OFFGRID", uuid)
                btServer = server
                while (true) { val s = server.accept(); attach(s, s.inputStream, s.outputStream, "BT ${s.remoteDevice.name ?: s.remoteDevice.address}") }
            } catch (e: Exception) { status("Bluetooth listener stopped") } finally { btServer?.close(); btServer = null }
        }
    }

    fun scanBluetooth() {
        val a = adapter ?: return status("This phone has no Bluetooth")
        try {
            startBluetooth()
            state.value = state.value.copy(bt = a.bondedDevices.map { Device(it.name ?: "Unnamed", it.address) })
            a.cancelDiscovery()
            status(if (a.startDiscovery()) "Scanning Bluetooth..." else "Scan failed. Turn on Bluetooth (and Location on Android 11 or older)")
        } catch (e: SecurityException) { status("Bluetooth permission denied") }
    }

    fun connectBluetooth(d: Device) = io.execute {
        var s: BluetoothSocket? = null
        try {
            val a = adapter ?: return@execute
            a.cancelDiscovery()
            status("Connecting to ${d.name}...")
            s = a.getRemoteDevice(d.address).createInsecureRfcommSocketToServiceRecord(uuid)
            s.connect()
            attach(s, s.inputStream, s.outputStream, "BT ${d.name}")
        } catch (e: Exception) {
            try { s?.close() } catch (_: IOException) {}
            status("Could not connect. Is OFFGRID open on ${d.name}?")
        }
    }

    /* Wi-Fi Direct */
    private fun result(ok: String) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() = status(ok)
        override fun onFailure(reason: Int) = status("Wi-Fi Direct failed ($reason). Check Wi-Fi and Location are on")
    }

    fun scanWifi() {
        try { p2p?.discoverPeers(channel ?: return, result("Scanning Wi-Fi Direct...")) ?: status("Wi-Fi Direct not supported") }
        catch (e: SecurityException) { status("Nearby devices permission denied") }
    }

    fun connectWifi(d: Device) {
        try {
            val config = WifiP2pConfig().apply { deviceAddress = d.address }
            p2p?.connect(channel ?: return, config, result("Invite sent. Accept it on ${d.name}"))
        } catch (e: SecurityException) { status("Nearby devices permission denied") }
    }

    private fun onGroup(info: WifiP2pInfo?) {
        if (info == null || !info.groupFormed) { tcpServer?.close(); tcpServer = null; return }
        if (info.isGroupOwner) {
            if (tcpServer != null) return
            io.execute {
                try {
                    val server = ServerSocket(port); tcpServer = server
                    while (true) { val s = server.accept(); attach(s, s.getInputStream(), s.getOutputStream(), "Wi-Fi ${s.inetAddress.hostAddress}") }
                } catch (_: IOException) {}
            }
        } else if (!dialing && linkNames.keys.none { it is Socket }) {
            dialing = true
            io.execute {
                for (attempt in 1..8) {
                    val s = Socket()
                    try {
                        s.connect(InetSocketAddress(info.groupOwnerAddress, port), 4000)
                        attach(s, s.getInputStream(), s.getOutputStream(), "Wi-Fi group"); break
                    } catch (e: IOException) { s.close(); Thread.sleep(1000) }
                }
                dialing = false
            }
        }
    }

    private fun register() {
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        ctx.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                try {
                    when (i.action) {
                        BluetoothDevice.ACTION_FOUND -> {
                            @Suppress("DEPRECATION") val d = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                            val dev = Device(d.name ?: "Unnamed", d.address)
                            state.value = state.value.copy(bt = state.value.bt.filter { it.address != dev.address } + dev)
                        }
                        BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> status("Bluetooth scan finished")
                        WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> p2p?.requestPeers(channel ?: return) { list ->
                            state.value = state.value.copy(wifi = list.deviceList.map { Device(it.deviceName, it.deviceAddress) })
                        }
                        WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> p2p?.requestConnectionInfo(channel ?: return) { onGroup(it) }
                    }
                } catch (_: SecurityException) {}
            }
        }, filter)
    }
}
