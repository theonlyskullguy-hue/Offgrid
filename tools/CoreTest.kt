import com.offgrid.app.*
val q = ArrayDeque<() -> Unit>()
fun pump() { var n = 0; while (q.isNotEmpty()) { q.removeFirst()(); check(++n < 10000) } }
fun link(a: Node, b: Node) { a.addLink(b) { x -> q.add { b.receive(a, x) } }; b.addLink(a) { x -> q.add { a.receive(b, x) } } }
fun cut(a: Node, b: Node) { a.removeLink(b); b.removeLink(a) }
fun main() {
    val a = Node(Identity.create(), "A"); val b = Node(Identity.create(), "B"); val c = Node(Identity.create(), "C")
    link(a, b); link(b, c); pump(); a.hello(); c.hello(); pump()
    check(c.me.id in a.contacts); println("PASS discovery across 2 hops")
    a.send(c.me.id, "relay"); pump()
    check(c.messages.single().text == "relay" && a.messages.single().delivered); println("PASS encrypted relay + delivery receipt")
    check(b.messages.isEmpty()); println("PASS relay cannot read")
    cut(b, c); a.send(c.me.id, "later"); pump()
    check(!a.messages.last().delivered); cut(a, b); link(b, c); pump()
    check(c.messages.last().text == "later"); println("PASS store and forward")
    link(a, b); pump(); check(a.messages.last().delivered); println("PASS late receipt")
    check(c.messages.size == 2); println("PASS no duplicates")
    a.send(c.me.id, "tamper"); val p = a.carry.values.last { it.type == MSG }
    val d = Node(c.me, "C2"); val bad = p.encode(); bad[bad.size - 1] = (bad[bad.size - 1] + 1).toByte()
    d.receive("x", bad); check(d.messages.isEmpty()); println("PASS tampered message rejected")
}
