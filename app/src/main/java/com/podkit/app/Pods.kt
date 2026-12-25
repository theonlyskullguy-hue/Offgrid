package com.podkit.app

/** Battery levels are percentages in steps of 10, or null when unknown. */
data class Pods(
    val model: String, val left: Int?, val right: Int?, val case: Int?,
    val leftCharging: Boolean, val rightCharging: Boolean, val caseCharging: Boolean
)

/** Reads Apple's "proximity pairing" BLE advertisement (manufacturer id 0x004C). */
fun parsePods(d: ByteArray): Pods? {
    if (d.size < 8 || d[0].toInt() != 0x07 || d[1].toInt() != 0x19) return null
    fun u(i: Int) = d[i].toInt() and 0xFF
    val model = when ((u(3) shl 8) or u(4)) {
        0x1920 -> "AirPods 4"
        0x1B20 -> "AirPods 4 (ANC)"
        else -> "Other AirPods or Beats"
    }
    val flipped = u(5) and 0x20 == 0
    fun level(n: Int) = if (n <= 10) n * 10 else null
    val high = u(6) shr 4
    val low = u(6) and 0x0F
    val charge = u(7) shr 4
    return Pods(
        model,
        level(if (flipped) high else low), level(if (flipped) low else high), level(u(7) and 0x0F),
        charge and (if (flipped) 2 else 1) != 0, charge and (if (flipped) 1 else 2) != 0, charge and 4 != 0
    )
}
