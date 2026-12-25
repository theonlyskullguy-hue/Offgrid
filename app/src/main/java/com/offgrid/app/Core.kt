package com.offgrid.app

import java.io.*
import java.security.*
import java.security.spec.*
import javax.crypto.*
import javax.crypto.spec.*

const val HELLO = 0
const val MSG = 1
const val ACK = 2
private const val DAY = 24 * 60 * 60 * 1000L

fun idOf(pub: ByteArray) = MessageDigest.getInstance("SHA-256").digest(pub).take(8).joinToString("") { "%02x".format(it) }

class Identity(val priv: PrivateKey, val pub: ByteArray) {
    val id = idOf(pub)
    private fun key(other: ByteArray): SecretKeySpec {
        val k = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(other))
        val ka = KeyAgreement.getInstance("ECDH"); ka.init(priv); ka.doPhase(k, true)
        val md = MessageDigest.getInstance("SHA-256"); md.update(ka.generateSecret())
        return SecretKeySpec(md.digest("offgrid-v1".toByteArray()), "AES")
    }
    private fun gcm(mode: Int, other: ByteArray, iv: ByteArray, aad: String, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(mode, key(other), GCMParameterSpec(128, iv)); c.updateAAD(aad.toByteArray())
        return c.doFinal(data)
    }
    fun seal(other: ByteArray, aad: String, data: ByteArray): Pair<ByteArray, ByteArray> {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        return iv to gcm(Cipher.ENCRYPT_MODE, other, iv, aad, data)
    }
    fun open(other: ByteArray, aad: String, iv: ByteArray, data: ByteArray) = gcm(Cipher.DECRYPT_MODE, other, iv, aad, data)
    companion object {
        fun create(): Identity {
            val g = KeyPairGenerator.getInstance("EC"); g.initialize(ECGenParameterSpec("secp256r1"))
            val kp = g.generateKeyPair()
            return Identity(kp.private, kp.public.encoded)
        }
        fun load(priv: ByteArray, pub: ByteArray) =
            Identity(KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(priv)), pub)
    }
}

class Packet(
    val type: Int, val id: String, val from: String, val to: String, val ttl: Int, val time: Long,
    val name: String, val pub: ByteArray, val ref: String = "",
    val iv: ByteArray = ByteArray(0), val data: ByteArray = ByteArray(0)
) {
    val aad get() = "$type|$id|$from|$to|$time|$ref"
    fun hop() = Packet(type, id, from, to, ttl - 1, time, name, pub, ref, iv, data)
    fun encode(): ByteArray {
        val b = ByteArrayOutputStream()
        DataOutputStream(b).apply {
            writeByte(type); writeUTF(id); writeUTF(from); writeUTF(to); writeByte(ttl); writeLong(time); writeUTF(name); writeUTF(ref)
            for (a in listOf(pub, iv, data)) { writeInt(a.size); write(a) }
        }
        return b.toByteArray()
    }
    companion object {
        fun decode(bytes: ByteArray): Packet {
            val d = DataInputStream(ByteArrayInputStream(bytes))
            val type = d.readByte().toInt(); val id = d.readUTF(); val from = d.readUTF(); val to = d.readUTF()
            val ttl = d.readByte().toInt(); val time = d.readLong(); val name = d.readUTF(); val ref = d.readUTF()
            fun arr(): ByteArray { val n = d.readInt(); require(n in 0..40000); return ByteArray(n).also { d.readFully(it) } }
            val pub = arr(); val iv = arr(); val data = arr()
            return Packet(type, id, from, to, ttl, time, name, pub, ref, iv, data)
        }
    }
}

class Contact(val id: String, val name: String, val pub: ByteArray)
data class Msg(val id: String, val peer: String, val text: String, val time: Long, val mine: Boolean, val delivered: Boolean)

/** Mesh router. Not thread safe: call from one thread. */
class Node(val me: Identity, var name: String, private val clock: () -> Long = System::currentTimeMillis) {
    val contacts = LinkedHashMap<String, Contact>()
    val messages = ArrayList<Msg>()
    val carry = LinkedHashMap<String, Packet>()   // store-and-forward queue
    private val seen = LinkedHashSet<String>()
    private val links = LinkedHashMap<Any, (ByteArray) -> Unit>()

    private fun newId() = java.util.UUID.randomUUID().toString()
    private fun see(id: String): Boolean {
        if (!seen.add(id)) return false
        if (seen.size > 5000) seen.remove(seen.first())
        return true
    }
    private fun broadcast(p: Packet, except: Any? = null) {
        val b = p.encode()
        links.filterKeys { it != except }.values.forEach { it(b) }
    }
    private fun keep(p: Packet) {
        carry[p.id] = p
        carry.values.removeAll { !(it.from == me.id && it.type == MSG) && clock() - it.time > DAY }
        while (carry.size > 500) {
            val old = carry.values.firstOrNull { it.from != me.id } ?: break
            carry.remove(old.id)
        }
    }
    fun restore(p: Packet) { see(p.id); carry[p.id] = p }

    private fun helloPacket() = Packet(HELLO, newId(), me.id, "*", 6, clock(), name, me.pub)
    fun hello() { val p = helloPacket(); see(p.id); broadcast(p) }

    fun addLink(key: Any, send: (ByteArray) -> Unit) {
        links[key] = send
        hello()
        carry.values.forEach { send(it.encode()) }
    }
    fun removeLink(key: Any) { links.remove(key) }

    fun send(peer: String, text: String) {
        val c = contacts[peer] ?: return
        val base = Packet(MSG, newId(), me.id, peer, 8, clock(), name, me.pub)
        val (iv, data) = me.seal(c.pub, base.aad, text.take(4000).toByteArray())
        val p = Packet(MSG, base.id, me.id, peer, 8, base.time, name, me.pub, "", iv, data)
        see(p.id); keep(p)
        messages.add(Msg(p.id, peer, text.take(4000), p.time, true, false))
        broadcast(p)
    }

    private fun ack(p: Packet) {
        val base = Packet(ACK, newId(), me.id, p.from, 8, clock(), name, me.pub, p.id)
        val (iv, data) = me.seal(p.pub, base.aad, p.id.toByteArray())
        val a = Packet(ACK, base.id, me.id, p.from, 8, base.time, name, me.pub, p.id, iv, data)
        see(a.id); keep(a); broadcast(a)
    }

    private fun learn(p: Packet) { contacts[p.from] = Contact(p.from, p.name.take(32), p.pub) }

    fun receive(link: Any, bytes: ByteArray) {
        try {
            val p = Packet.decode(bytes)
            if (p.from == me.id || idOf(p.pub) != p.from) return
            if (p.to == me.id) {
                val plain = String(me.open(p.pub, p.aad, p.iv, p.data))   // throws if forged
                learn(p)
                if (p.type == MSG) {
                    if (messages.none { it.id == p.id }) messages.add(Msg(p.id, p.from, plain, p.time, false, true))
                    see(p.id); ack(p)
                } else if (p.type == ACK && plain == p.ref) {
                    carry.remove(p.ref)
                    val i = messages.indexOfFirst { it.id == p.ref && it.peer == p.from }
                    if (i >= 0) messages[i] = messages[i].copy(delivered = true)
                }
                return
            }
            if (!see(p.id)) return
            if (p.type == HELLO) learn(p)
            if (p.type == ACK && carry[p.ref]?.let { it.from == p.to && it.to == p.from } == true) carry.remove(p.ref)
            if (p.ttl <= 1) return
            val next = p.hop()
            if (p.type != HELLO) keep(next)
            broadcast(next, link)
        } catch (_: Exception) { /* drop malformed or forged packets */ }
    }
}
