package atc

import kotlin.math.roundToInt
import ru.nsk.kstatemachine.statemachine.ProcessingResult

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

/**
 * Feeds a line of commands to the plane's state machine, in order. A command the current phase does not accept
 * (the machine ignores the event) stops the line: the pilot reads back what was applied, then "unable …".
 * Returns the readback and the phase-change event, if any.
 */
fun Sim.apply(p: Plane, cmds: List<Cmd>): Pair<String, Event?> {
    val before = p.phase
    val parts = mutableListOf<String>()
    var refusal: String? = null
    for (c in cmds) {
        val ev = when (c) {
            is Cmd.Heading -> HeadingEvent
            is Cmd.Altitude -> if (c.ft in 2000..25000) AltitudeEvent else null.also { refusal = "altitude ${altLabel(c.ft.toDouble())}" }
            is Cmd.Speed -> if (c.kt in p.type.vmin..p.type.vmax) SpeedEvent else null.also { refusal = "speed ${c.kt}" }
            is Cmd.Direct -> air.fix(c.fix)?.let(::DirectEvent).also { if (it == null) refusal = "unknown fix ${c.fix}" }
            is Cmd.Ils -> air.runway(c.runway)?.let(::IlsEvent).also { if (it == null) refusal = "runway ${c.runway} not in use" }
            Cmd.GoAround -> GoAroundEvent
            Cmd.Handoff -> HandoffEvent
        } ?: break
        val phaseBefore = p.phase
        if (p.fsm.process(ev) != ProcessingResult.PROCESSED) { refusal = refusal(p.phase, c); break }
        parts += when (c) {
            is Cmd.Heading -> {
                p.cmdHdg = c.hdg.toDouble(); p.turnDir = c.dir
                when (c.dir) { 'L' -> "turn left heading %03d"; 'R' -> "turn right heading %03d"; else -> "heading %03d" }.format(c.hdg)
            }
            is Cmd.Altitude -> {
                val verb = if (c.ft > p.alt) "climb" else "descend"
                p.cmdAlt = c.ft.toDouble()
                "$verb ${if (c.ft >= TRANSITION_ALT) altLabel(c.ft.toDouble()) else "${c.ft} ft"}"
            }
            is Cmd.Speed -> { p.cmdIas = c.kt.toDouble(); "speed ${c.kt}" }
            is Cmd.Direct -> "direct ${c.fix}"
            is Cmd.Ils -> {
                // leaving own navigation: keep the present heading until vectored
                if (phaseBefore == Phase.INBOUND || phaseBefore == Phase.DIRECT) { p.cmdHdg = p.hdg; p.turnDir = null }
                "cleared ILS ${c.runway}"
            }
            Cmd.GoAround -> "going around"
            Cmd.Handoff -> "contact Kuala Lumpur Tower, good day"
        }
    }
    val event = entered(p, before)
    if (p.phase == Phase.GO_AROUND && before != Phase.GO_AROUND) parts += "runway heading %03d, climb 3000 ft".format(p.cmdHdg.roundToInt())
    refusal?.let { parts += "unable $it" }
    return parts.joinToString(", ").replaceFirstChar { it.uppercase() } + ", ${p.callsign}" to event
}
