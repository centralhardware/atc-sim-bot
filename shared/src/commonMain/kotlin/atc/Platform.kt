package atc

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow

/** A data file (airspace.json, scenarios/…, wmkk_ground.json, coastline.json): classpath on the JVM, fetched in the browser. */
expect fun resourceText(path: String): String?

/** Wall-clock milliseconds (only for feed timestamps, never for the sim's own time). */
expect fun nowMs(): Long

fun rad(deg: Double) = deg * PI / 180.0
fun deg(rad: Double) = rad * 180.0 / PI

/**
 * printf-style formatting that works on every platform: %s %d %f with flags '-' and '0', a width and a precision
 * ("%03d", "%-7s", "%4.1f", "%.0f"). Rounds half away from zero, like java.util.Formatter.
 */
fun String.fmt(vararg args: Any?): String {
    var i = 0
    return Regex("%(-?)(0?)(\\d*)(?:\\.(\\d+))?([dsf%])").replace(this) { m ->
        val (left, zero, widthS, precS, conv) = m.destructured
        if (conv == "%") return@replace "%"
        val a = args[i++]
        val text = when (conv) {
            "d" -> (a as Number).toLong().toString()
            "f" -> fixed((a as Number).toDouble(), precS.toIntOrNull() ?: 6)
            else -> a.toString()
        }
        val w = widthS.toIntOrNull() ?: 0
        when {
            left == "-" -> text.padEnd(w)
            zero == "0" && conv != "s" -> if (text.startsWith("-")) "-" + text.drop(1).padStart(w - 1, '0') else text.padStart(w, '0')
            else -> text.padStart(w)
        }
    }
}

private fun fixed(v: Double, prec: Int): String {
    if (v.isNaN() || v.isInfinite()) return v.toString()
    val scale = 10.0.pow(prec)
    val r = floor(abs(v) * scale + 0.5)
    val neg = v < 0 && r != 0.0
    val digits = r.toLong().toString().padStart(prec + 1, '0')
    val s = if (prec == 0) digits else digits.dropLast(prec) + "." + digits.takeLast(prec)
    return if (neg) "-$s" else s
}
