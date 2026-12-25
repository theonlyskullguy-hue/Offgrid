import com.podkit.app.*
fun main() {
    fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    val p = parsePods(b(7, 0x19, 1, 0x1B, 0x20, 0x20, 0x89, 0x5A))!!
    check(p.model == "AirPods 4 (ANC)" && p.left == 90 && p.right == 80 && p.case == 100)
    check(p.leftCharging && !p.rightCharging && p.caseCharging)
    val f = parsePods(b(7, 0x19, 1, 0x19, 0x20, 0, 0x8F, 0x0F))!!
    check(f.left == 80 && f.right == null && f.case == null)
    check(parsePods(b(1, 2, 3)) == null)
    println("PASS parser")
}
