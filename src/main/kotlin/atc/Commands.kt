package atc

import kotlin.math.roundToInt

sealed interface Cmd {
    data class Heading(val hdg: Int, val dir: Char?) : Cmd
    data class Altitude(val ft: Int) : Cmd
    data class Speed(val kt: Int) : Cmd
    data class Direct(val fix: String) : Cmd
    data class Ils(val runway: String) : Cmd
    data object GoAround : Cmd
    data object Handoff : Cmd
}

private val HDG = Regex("([HLR])(\\d{1,3})")
private val ALT = Regex("A(\\d{1,3})")
private val FL = Regex("FL(\\d{2,3})")
private val SPD = Regex("S(\\d{3})")
private val ILS = Regex("ILS(\\w+)")

/** Parses "H270 A50 S210", "DCT VKL", "ILS 32L", "GA", "HO". Returns null if any token is invalid. */
fun parseCommands(line: String): List<Cmd>? {
    val t = line.uppercase().trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (t.isEmpty()) return null
    val out = mutableListOf<Cmd>()
    var i = 0
    while (i < t.size) {
        val tok = t[i]
        HDG.matchEntire(tok)?.let { m ->
            val h = m.groupValues[2].toInt()
            if (h !in 1..360) return null
            out += Cmd.Heading(h, m.groupValues[1][0].takeIf { it != 'H' })
            i++; return@let
        } ?: FL.matchEntire(tok)?.let { m ->
            out += Cmd.Altitude(m.groupValues[1].toInt() * 100); i++
        } ?: ALT.matchEntire(tok)?.let { m ->
            out += Cmd.Altitude(m.groupValues[1].toInt() * 100); i++
        } ?: SPD.matchEntire(tok)?.let { m ->
            out += Cmd.Speed(m.groupValues[1].toInt()); i++
        } ?: when {
            tok == "DCT" && i + 1 < t.size -> { out += Cmd.Direct(t[i + 1]); i += 2 }
            tok == "ILS" && i + 1 < t.size -> { out += Cmd.Ils(t[i + 1]); i += 2 }
            ILS.matchEntire(tok) != null -> { out += Cmd.Ils(ILS.matchEntire(tok)!!.groupValues[1]); i++ }
            tok == "GA" -> { out += Cmd.GoAround; i++ }
            tok == "HO" -> { out += Cmd.Handoff; i++ }
            else -> return null
        }
    }
    return out
}

/** Applies commands to a plane. Returns the pilot readback, or a refusal/"say again" text. */
fun Sim.apply(p: Plane, cmds: List<Cmd>): String {
    // validate everything first, so a line is applied all-or-nothing
    for (c in cmds) when (c) {
        is Cmd.Altitude -> if (c.ft !in 2000..25000) return "Unable altitude ${altLabel(c.ft.toDouble())}, ${p.callsign}"
        is Cmd.Speed -> if (c.kt !in p.type.vmin..p.type.vmax) return "Unable speed ${c.kt}, ${p.callsign}"
        is Cmd.Direct -> if (air.fix(c.fix) == null) return "Say again the fix, ${p.callsign}"
        is Cmd.Ils -> if (air.runway(c.runway) == null) return "Say again the runway, ${p.callsign}"
        Cmd.Handoff -> if (!p.locEst) return "Not established yet, ${p.callsign}"
        else -> {}
    }
    val parts = mutableListOf<String>()
    for (c in cmds) when (c) {
        is Cmd.Heading -> {
            p.clearApproach(); p.dct = null
            p.tgtHdg = c.hdg.toDouble(); p.turnDir = c.dir
            parts += when (c.dir) { 'L' -> "turn left heading %03d"; 'R' -> "turn right heading %03d"; else -> "heading %03d" }.format(c.hdg)
        }
        is Cmd.Altitude -> {
            if (p.gsEst) p.clearApproach()
            val verb = if (c.ft > p.alt) "climb" else "descend"
            p.tgtAlt = c.ft.toDouble()
            parts += "$verb ${if (c.ft >= TRANSITION_ALT) altLabel(c.ft.toDouble()) else "${c.ft} ft"}"
        }
        is Cmd.Speed -> { p.tgtIas = c.kt.toDouble(); parts += "speed ${c.kt}" }
        is Cmd.Direct -> { p.clearApproach(); p.dct = air.fix(c.fix); p.turnDir = null; parts += "direct ${c.fix}" }
        is Cmd.Ils -> { p.ils = air.runway(c.runway); p.locEst = false; p.gsEst = false; parts += "cleared ILS ${c.runway}" }
        Cmd.GoAround -> {
            goAround(p, "ATC instruction")
            parts += "going around, runway heading %03d, climb 3000 ft".format(p.tgtHdg.roundToInt())
        }
        Cmd.Handoff -> {
            p.handedOff = true; score += 2; note("${p.callsign} handed to tower +2")
            parts += "contact Kuala Lumpur Tower, good day"
        }
    }
    return parts.joinToString(", ").replaceFirstChar { it.uppercase() } + ", ${p.callsign}"
}
