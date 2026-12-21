package atc

import kotlinx.serialization.Serializable

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.max
import ru.nsk.kstatemachine.statemachine.ProcessingResult

@Serializable
sealed interface Cmd {
    @Serializable data class Heading(val hdg: Int, val dir: Char?) : Cmd
    @Serializable data class Altitude(val ft: Int) : Cmd
    @Serializable data class Speed(val kt: Int) : Cmd
    /** Direct to [fix], then on through [then] in order. */
    @Serializable data class Direct(val fix: String, val then: List<String> = emptyList()) : Cmd
    /** ILS clearance; [via] names a transition (IAF) or procedure fix the plane then flies on its own. */
    @Serializable data class Ils(val runway: String, val via: String? = null) : Cmd
    /** Visual approach clearance: only with the field in sight; the crew then flies itself to a short final. */
    @Serializable data class Visual(val runway: String) : Cmd
    /** Hold over a fix as published. */
    @Serializable data class Hold(val fix: String) : Cmd
    @Serializable data object GoAround : Cmd
    @Serializable data object Handoff : Cmd
    @Serializable data object ResumeStar : Cmd
    /** "KAKAK 3J arrival": a different STAR by its published name, joined at its nearest fix (or the fix just sent direct to). */
    @Serializable data class Star(val name: String) : Cmd
    /** An information request: the pilot answers with the current value, nothing changes. */
    @Serializable data class Report(val kind: ReportKind) : Cmd
    /** "Expect ILS approach runway 32L": changes the planned runway only; a STAR is kept until vectored. */
    @Serializable data class Expect(val runway: String) : Cmd
    /** Expedite the climb/descent to the cleared level; [fpm] = "at N feet per minute or greater". */
    @Serializable data class Expedite(val fpm: Int? = null) : Cmd
    /** Delaying 360° turns to [dir]; [count] null = until advised. */
    @Serializable data class Orbit(val dir: Char, val count: Int? = 1) : Cmd
    /** Reply to a weather deviation request; [deg]/[dir] limit or set it ("up to 20 degrees left"). */
    @Serializable data class Deviation(val approved: Boolean, val deg: Int? = null, val dir: Char? = null) : Cmd
    /** Roger / affirm / negative / correct: no clearance, no readback (negative + an instruction corrects a readback). */
    @Serializable data class Ack(val kind: AckKind) : Cmd
    /** Descend via the STAR's published altitude and speed constraints; [floorFt] = "to/not below", [speedKt] = "except maintain". */
    @Serializable data class DescendVia(val floorFt: Int? = null, val speedKt: Int? = null) : Cmd
    /** "Unable" to the plane's pending request; "expect … in N miles/minutes" sets when it may ask again. */
    @Serializable data class Refuse(val inMin: Int? = null, val inNm: Int? = null) : Cmd
    /** "Approved" / "approved as requested": yes to the plane's pending request, resolved against it in [Sim.apply]. */
    @Serializable data object Approve : Cmd
    /** Climb via the SID: its lateral path and minimum altitudes, to [levelFt] if given. */
    @Serializable data class ClimbVia(val levelFt: Int? = null) : Cmd
    /** "No speed restriction" / "high speed approved": no ATC, STAR or 250-below-FL100 limit until the approach. */
    @Serializable data object NoSpeedRestriction : Cmd
    /** "Resume normal speed": back to the published speed restrictions. */
    @Serializable data object ResumeNormalSpeed : Cmd
    /** To tower, about a departure holding short: released. */
    @Serializable data object Release : TowerCmd
    /** To tower, about a departure holding short: not released, hold it. */
    @Serializable data object NoRelease : TowerCmd
    /** To tower: no departure without an individual release until resumed. */
    @Serializable data object StopDepartures : TowerCmd
    @Serializable data object ResumeDepartures : TowerCmd
}

/** Coordination with tower, not an instruction to a pilot: [GameCore] answers these as tower. */
sealed interface TowerCmd : Cmd

@Serializable
enum class AckKind { ROGER, AFFIRM, NEGATIVE, CORRECT }

@Serializable
enum class ReportKind { LEVEL, HEADING, SPEED, POSITION, INTENTIONS, ESTABLISHED, STAR, FIELD_IN_SIGHT }


private val HDG = Regex("([HLR])(\\d{1,3})")
private val ALT = Regex("A(\\d{1,3})")
private val FL = Regex("FL(\\d{2,3})")
private val SPD = Regex("S(\\d{3})")
private val ILS = Regex("ILS(\\w+)")
private val VIS = Regex("VIS(\\d{2}[LRC]?)")
private val ORB = Regex("([LR])(\\d|\\*)?")
private val FIX_TOKEN = Regex("[A-Z]{2,5}\\d{0,3}")
private val KEYWORD_TOKENS = setOf("DCT", "ILS", "EXP", "GA", "HO", "RS", "FL", "HOLD", "VIA", "DEV", "EXD", "EXC", "VIS", "R", "ROG", "AFF", "NEG", "DVS", "CVS", "UNABLE", "UNA", "NSR", "RNS", "REL", "NREL", "STOP", "RESUME")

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
            tok == "DCT" && i + 1 < t.size -> {
                // "DCT PUGER KK801": every following fix-like token is chained
                var j = i + 2
                while (j < t.size && FIX_TOKEN.matches(t[j]) && t[j] !in KEYWORD_TOKENS && FL.matchEntire(t[j]) == null) j++
                out += Cmd.Direct(t[i + 1], t.subList(i + 2, j).toList()); i = j
            }
            tok == "ILS" && i + 1 < t.size -> {
                val via = t.getOrNull(i + 3)?.takeIf { t.getOrNull(i + 2) == "VIA" }
                out += Cmd.Ils(t[i + 1], via); i += if (via != null) 4 else 2
            }
            ILS.matchEntire(tok) != null -> {
                val via = t.getOrNull(i + 2)?.takeIf { t.getOrNull(i + 1) == "VIA" }
                out += Cmd.Ils(ILS.matchEntire(tok)!!.groupValues[1], via); i += if (via != null) 3 else 1
            }
            tok == "VIS" && i + 1 < t.size -> { out += Cmd.Visual(t[i + 1]); i += 2 }
            VIS.matchEntire(tok) != null -> { out += Cmd.Visual(VIS.matchEntire(tok)!!.groupValues[1]); i++ }
            tok == "HOLD" && i + 1 < t.size -> { out += Cmd.Hold(t[i + 1]); i += 2 }
            tok == "GA" -> { out += Cmd.GoAround; i++ }
            tok == "CVS" -> {
                // "CVS FL240": climb via the SID to that level
                val a = t.getOrNull(i + 1)?.let { FL.matchEntire(it) ?: ALT.matchEntire(it) }
                out += Cmd.ClimbVia(a?.groupValues?.get(1)?.toInt()?.times(100)); i += if (a != null) 2 else 1
            }
            tok == "DVS" -> {
                // "DVS S250 A70": modifiers right after DVS belong to it
                var floor: Int? = null; var spd: Int? = null; i++
                while (i < t.size) {
                    val a = FL.matchEntire(t[i]) ?: ALT.matchEntire(t[i]); val sp = SPD.matchEntire(t[i])
                    if (a != null && floor == null) floor = a.groupValues[1].toInt() * 100
                    else if (sp != null && spd == null) spd = sp.groupValues[1].toInt()
                    else break
                    i++
                }
                out += Cmd.DescendVia(floor, spd)
            }
            tok == "R" || tok == "ROG" || tok == "ROGER" -> { out += Cmd.Ack(AckKind.ROGER); i++ }
            tok == "AFF" || tok == "AFFIRM" -> { out += Cmd.Ack(AckKind.AFFIRM); i++ }
            tok == "NEG" || tok == "NEGATIVE" -> { out += Cmd.Ack(AckKind.NEGATIVE); i++ }
            tok == "UNABLE" || tok == "UNA" -> { out += Cmd.Refuse(); i++ }
            tok == "NSR" -> { out += Cmd.NoSpeedRestriction; i++ }
            tok == "RNS" -> { out += Cmd.ResumeNormalSpeed; i++ }
            tok == "CORRECT" -> { out += Cmd.Ack(AckKind.CORRECT); i++ }
            tok == "HO" -> { out += Cmd.Handoff; i++ }
            tok == "REL" -> { out += Cmd.Release; i++ }
            tok == "NREL" -> { out += Cmd.NoRelease; i++ }
            tok == "STOP" -> { out += Cmd.StopDepartures; i++ }
            tok == "RESUME" -> { out += Cmd.ResumeDepartures; i++ }
            tok == "RS" -> { out += Cmd.ResumeStar; i++ }
            tok == "DEV" && i + 1 < t.size && t[i + 1] in setOf("OK", "NO") -> {
                val lim = t.getOrNull(i + 2)?.let { HDG.matchEntire(it) }?.takeIf { it.groupValues[1] != "H" }
                out += Cmd.Deviation(t[i + 1] == "OK", lim?.groupValues?.get(2)?.toInt(), lim?.groupValues?.get(1)?.get(0))
                i += if (lim != null) 3 else 2
            }
            tok == "ORB" && i + 1 < t.size && ORB.matches(t[i + 1]) -> {
                val m = ORB.matchEntire(t[i + 1])!!
                out += Cmd.Orbit(m.groupValues[1][0], if (m.groupValues[2] == "*") null else m.groupValues[2].ifEmpty { "1" }.toInt()); i += 2
            }
            tok == "X" || tok == "EXD" || tok == "EXC" -> { out += Cmd.Expedite(); i++ }
            tok == "EXP" && i + 1 < t.size -> {
                val r = if (t[i + 1] == "ILS" && i + 2 < t.size) t[i + 2] else t[i + 1]
                out += Cmd.Expect(r); i += if (t[i + 1] == "ILS") 3 else 2
            }
            tok == "?A" -> { out += Cmd.Report(ReportKind.LEVEL); i++ }
            tok == "?H" -> { out += Cmd.Report(ReportKind.HEADING); i++ }
            tok == "?S" -> { out += Cmd.Report(ReportKind.SPEED); i++ }
            tok == "?P" -> { out += Cmd.Report(ReportKind.POSITION); i++ }
            tok == "?I" -> { out += Cmd.Report(ReportKind.INTENTIONS); i++ }
            tok == "?F" -> { out += Cmd.Report(ReportKind.FIELD_IN_SIGHT); i++ }
            else -> return null
        }
    }
    return out
}

/** The commands that grant [p]'s pending request: its weather deviation, else its last request read as a clearance. */
private fun approvedRequest(p: Plane): List<Cmd>? =
    if (p.devRequest != null) listOf(Cmd.Deviation(true))
    else p.pendingRequest?.substringAfter("request ", "")?.let { parsePhrase(it) }?.filter { it !is Cmd.Approve }?.ifEmpty { null }

/**
 * Feeds a line of commands to the plane's state machine, in order. A command the current phase does not accept
 * (the machine ignores the event) stops the line: the pilot reads back what was applied, then "unable …".
 * Returns the readback and the phase-change event, if any.
 */
fun Sim.apply(p: Plane, cmds: List<Cmd>): Pair<String, Event?> {
    // "approved": what the plane asked for (its deviation, or the clearance its last request names)
    if (cmds.any { it is Cmd.Approve }) {
        val granted = approvedRequest(p) ?: return "Say again, approved for what, ${Phrase.callsign(p)}" to null
        return apply(p, cmds.flatMap { if (it is Cmd.Approve) granted else listOf(it) })
    }
    val before = p.phase
    val parts = mutableListOf<String>()
    var refusal: String? = null
    /** A "negative …" answer in place of "unable …". */
    var negativeReply: String? = null
    p.lastAtcAt = simTime
    if (cmds.any { it !is Cmd.Ack && it !is Cmd.Report && it !is Cmd.Refuse }) p.stats.instructions++
    p.pendingReportAt = null   // any transmission to the plane acknowledges its last report
    val negative = cmds.any { it == Cmd.Ack(AckKind.NEGATIVE) }
    // refusing the plane's request: "unable", or "negative" with no wrong readback to correct
    if (cmds.all { it is Cmd.Ack || it is Cmd.Refuse } && (cmds.any { it is Cmd.Refuse } || negative && p.misheard == null)) {
        val r = cmds.filterIsInstance<Cmd.Refuse>()
        val laterS = r.firstNotNullOfOrNull { it.inMin?.times(60.0) } ?: r.firstNotNullOfOrNull { it.inNm?.let { nm -> nm * 3600.0 / max(p.ias, 150.0) } }
        // a plain refusal: no repeat for a few minutes; "expect … in N": the call is re-armed for then
        p.fsm.process(RequestRefusedEvent(simTime + (laterS ?: REFUSED_REQUEST_S), later = laterS != null))
        val cont = when { p.phase == Phase.ON_STAR -> ", continuing on the STAR"; p.departure && p.sid != null && p.phase == Phase.DEPARTING -> ", continuing on the SID"; else -> "" }
        return "Roger$cont, ${Phrase.callsign(p)}" to null
    }
    if (cmds.all { it is Cmd.Ack }) {
        val wrong = p.misheard
        if (cmds.any { it == Cmd.Ack(AckKind.CORRECT) || it == Cmd.Ack(AckKind.ROGER) || it == Cmd.Ack(AckKind.AFFIRM) }) p.misheard = null
        // "negative" alone after a wrong readback: the pilot asks for the correct value
        if (negative && wrong != null) return "Say again ${if (wrong is Cmd.Heading) "heading" else "level"}, ${Phrase.callsign(p)}" to null
        return "" to null   // pilots don't read back a roger
    }
    if (negative) p.misheard = null
    for (c in cmds) {
        if (c is Cmd.Ack || c is Cmd.Refuse) continue
        if (c is Cmd.DescendVia) {
            if (p.phase != Phase.ON_STAR) { refusal = "descend via STAR, not on the STAR"; break }
            p.viaStar = true; p.altAssigned = false; p.levelReported = false
            p.viaFloor = c.floorFt?.toDouble(); p.viaSpeed = c.speedKt?.toDouble()
            if (c.speedKt != null) { p.cmdIas = c.speedKt.toDouble() }
            parts += "descending via ${spokenStar(p)}" +
                (c.floorFt?.let { if (c.speedKt == null && cmds.size == 1) " to ${Phrase.level(it.toDouble())}" else ", not below ${Phrase.level(it.toDouble())}" } ?: "") +
                (c.speedKt?.let { ", except maintain ${Phrase.speed(it.toDouble())}" } ?: "")
            continue
        }
        if (c is Cmd.ClimbVia) {
            if (p.phase != Phase.DEPARTING || p.sid == null) { refusal = "climb via SID, not on a SID"; break }
            c.levelFt?.let { lv ->
                if (lv !in 2000..45000) { refusal = Phrase.level(lv.toDouble()); return@let }
                p.cmdAlt = lv.toDouble(); p.altAssigned = true; p.levelReported = false
            }
            if (refusal != null) break
            parts += "climbing via ${Phrase.procedure(p.sid!!.name)} departure" + (c.levelFt?.let { " to ${Phrase.level(it.toDouble())}" } ?: "")
            continue
        }
        if (c is Cmd.Report) { parts += report(p, c.kind); continue }
        if (c is Cmd.Deviation && !c.approved) {
            p.devRequest = null
            parts += "roger, continuing on track"
            continue
        }
        if (c is Cmd.Expedite) {
            val dh = p.cmdAlt - p.alt
            if (abs(dh) < 100) { refusal = "already at ${Phrase.level(p.cmdAlt)}"; break }
            // speed brakes can't slow it down at the same time: refuse while decelerating below 250 kt on the way down
            if (dh < 0 && c.fpm == null && p.ias < 250 && p.cmdIas < p.ias - 5) { refusal = "to expedite, reducing speed"; break }
            p.expediteFpm = (c.fpm ?: 0).toDouble()
            parts += (if (dh > 0) "expediting climb to " else "expediting descent to ") + Phrase.level(p.cmdAlt) +
                (c.fpm?.let { " at ${Phrase.digits(it.toString())} feet per minute or greater" } ?: "")
            continue
        }
        if (c is Cmd.NoSpeedRestriction || c is Cmd.ResumeNormalSpeed) {
            if (p.phase.terminal || p.phase.onLocaliser) { refusal = refusal(p.phase, c); break }
            val free = c is Cmd.NoSpeedRestriction
            if (p.fsm.process(if (free) NoSpeedRestrictionEvent else ResumeNormalSpeedEvent) != ProcessingResult.PROCESSED) {
                refusal = if (free) "already no speed restriction" else "already on published speeds"; break
            }
            if (!free) p.viaSpeed = null
            parts += if (free) "no speed restriction" else "resuming normal speed"
            continue
        }
        if (c is Cmd.Expect) {
            val r = air.runway(c.runway)
            if (r == null) { refusal = "${Phrase.runway(c.runway)} not available"; break }
            p.expectRwy = r.id
            parts += "expect ILS approach ${Phrase.runway(r.id)}"
            continue
        }
        val ev = when (c) {
            is Cmd.Heading -> HeadingEvent
            is Cmd.Altitude -> if (c.ft in 2000..25000) AltitudeEvent else null.also { refusal = Phrase.level(c.ft.toDouble()) }
            is Cmd.Speed -> if (c.kt in p.type.vmin..p.type.vmax) SpeedEvent else null.also {
                refusal = "speed ${Phrase.speed(c.kt.toDouble())}, " +
                    if (c.kt < p.type.vmin) "minimum speed ${Phrase.speed(p.type.vmin.toDouble())}" else "maximum speed ${Phrase.speed(p.type.vmax.toDouble())}"
            }
            is Cmd.Direct -> {
                // an unknown fix is refused (a `?.let { …; null } ?:` here once fell through to `!!` and threw)
                val unknown = c.fix.takeIf { air.fix(it) == null } ?: c.then.firstOrNull { air.fix(it) == null }
                val f = air.fix(c.fix)
                if (unknown != null || f == null) { refusal = "unknown fix ${unknown ?: c.fix}"; null }
                else DirectEvent(f, starLegOf(p, f).takeIf { c.then.isEmpty() })
            }
            is Cmd.Ils -> air.runway(c.runway)?.let { r ->
                // far above the glide path and already close in: a real crew can't make it
                if (p.phase != Phase.ON_STAR && aboveGlidePath(p, r) > TOO_HIGH_FT && (p.pos - r.thr).len() < 15) { refusal = "too high for the approach"; null }
                else {
                    val app = air.approach(r.id)
                    val legs = c.via?.let { v -> app?.legsVia(v) ?: run { refusal = "no approach ${Phrase.runway(r.id)} via ${spokenFix(v)}"; return@let null } }
                    // no "via": from the STAR, the transition at its clearance limit; on a direct, the transition at that fix
                    val from = when (p.phase) { Phase.ON_STAR -> p.fsm.star.legs.last().fix; Phase.DIRECT -> p.fsm.fix; Phase.HOLDING -> p.fsm.holdFix; else -> null }
                    // a direct to a fix with no transition: to that fix, then the localiser, if it lies out on the approach side
                    val ahead = from != null && (r.thr - from.pos).let { d -> d.x * unit(r.course).x + d.y * unit(r.course).y } > 3
                    val implied = when {
                        c.via != null || from == null -> null
                        else -> app?.legsVia(from.name) ?: if (p.phase == Phase.DIRECT && ahead) listOf(StarLeg(from, null, null)) else null
                    }
                    if (c.via != null && legs == null) null
                    else IlsEvent(r, legs ?: implied ?: emptyList(), app?.missedFix, app?.holdInbound ?: r.course, app?.holdLeft ?: false)
                }
            }.also { if (it == null && refusal == null) refusal = "${Phrase.runway(c.runway)} not in use" }
            is Cmd.Hold -> air.fix(c.fix)?.let { f ->
                // published hold: an approach fix holds inbound on the final course, any other fix inbound from where the plane is
                val app = air.approaches.firstOrNull { a -> a.missedFix === f || (a.transitions.values.flatten() + a.final).any { it.fix === f } }
                val pub = air.publishedHold(f.name)
                val inbound = when {
                    pub != null -> pub.inbound
                    app == null -> (f.pos - p.pos).bearing()
                    app.missedFix === f -> app.holdInbound
                    else -> air.runways.first { it.id == app.runway }.course
                }
                if (pub != null) HoldEvent(f, inbound, pub.turn == "L", pub.minutes * 60, pub.maxKt?.toDouble())
                else HoldEvent(f, inbound, app?.missedFix === f && app.holdLeft)
            }.also { if (it == null) refusal = "unknown fix ${c.fix}" }
            is Cmd.Visual -> air.runway(c.runway)?.let { r ->
                // the crew must have the field: reported, or visual conditions within ~20 NM
                if (!p.fieldInSight && !fieldVisible(p)) { negativeReply = "negative, field not in sight"; null } else VisualEvent(r)
            }.also { if (it == null && refusal == null && negativeReply == null) refusal = "${Phrase.runway(c.runway)} not in use" }
            Cmd.GoAround -> GoAroundEvent
            Cmd.Handoff -> HandoffEvent
            Cmd.ResumeStar -> ResumeStarEvent(rejoinLeg(p)).also {
                // lateral only: the vertical needs "descend via STAR" again
                p.viaStar = false; p.cmdAlt = p.alt; p.altAssigned = false
            }
            is Cmd.Deviation -> {
                val req = p.devRequest
                val dir = c.dir ?: req?.second
                val deg = listOfNotNull(c.deg, req?.first).minOrNull() ?: 20
                if (dir == null) { refusal = "say direction of deviation"; null }
                else { p.devHdg = norm360(p.hdg + if (dir == 'L') -deg.toDouble() else deg.toDouble()); p.devDeg = deg; p.devDir = dir; DeviationEvent }
            }
            is Cmd.Orbit -> { p.orbitDir = c.dir; p.orbitCount = c.count; p.orbitTurned = 0.0; OrbitEvent }
            is Cmd.Report, is Cmd.Expect, is Cmd.Ack, is Cmd.DescendVia, is Cmd.ClimbVia, is Cmd.Refuse, Cmd.Approve, Cmd.NoSpeedRestriction, Cmd.ResumeNormalSpeed, is TowerCmd -> null
            is Cmd.Star -> {
                // by full name, or by its fix alone when that is one STAR to a runway in use
                val s = air.stars.firstOrNull { it.name == c.name }
                    ?: air.stars.filter { it.name.substringBefore(' ') == c.name && air.runway(it.runway) != null }.singleOrNull()
                when {
                    s == null -> {
                        // a STAR of the other runway direction: say which one is in use from that fix
                        val inUse = air.stars.firstOrNull { it.name.substringBefore(' ') == c.name.substringBefore(' ') }
                        refusal = if (' ' in c.name && inUse != null) "${Phrase.procedure(c.name)} not in use, ${Phrase.procedure(inUse.name)} arrival for ${Phrase.runway(inUse.runway)}"
                            else "unknown arrival ${if (' ' in c.name) Phrase.procedure(c.name) else spokenFix(c.name)}"
                        null
                    }
                    air.runway(s.runway) == null -> { refusal = "${Phrase.procedure(s.name)} arrival, ${Phrase.runway(s.runway)} not in use"; null }
                    else -> {
                        // "direct KAKAK, KAKAK 3J arrival": joins at that fix; else at the STAR fix nearest the plane
                        val sent = (cmds.getOrNull(cmds.indexOf(c) - 1) as? Cmd.Direct)?.fix
                        val leg = s.legs.indexOfFirst { it.fix.name == sent }.takeIf { it >= 0 }
                            // the STAR it is already flying: carries on from where it is, never back to a fix behind
                            ?: if (s === p.fsm.star && p.phase == Phase.ON_STAR) p.fsm.leg
                            else joinLeg(s, p.pos)
                        // lateral only, as for "resume STAR": the vertical needs "descend via STAR" again
                        if (p.phase != Phase.ON_STAR) { p.viaStar = false; p.cmdAlt = p.alt; p.altAssigned = false }
                        StarEvent(s, leg)
                    }
                }
            }
        } ?: break
        val phaseBefore = p.phase
        if (p.fsm.process(ev) != ProcessingResult.PROCESSED) { refusal = refusal(p.phase, c); break }
        // occasionally the pilot mishears a heading or level, reads it back wrong and flies it
        // ... but not a correction ("negative, descend 3000")
        val misheard = !negative && (c is Cmd.Heading || c is Cmd.Altitude) && rnd.nextDouble() < readbackErrorRate
        if (misheard) p.misheard = c else if (c is Cmd.Heading || c is Cmd.Altitude) p.misheard = null
        parts += when (c) {
            is Cmd.Heading -> {
                p.route.clear()
                val h = if (misheard) norm360(c.hdg + if (rnd.nextBoolean()) 10.0 else -10.0).let { if (it == 0.0) 360.0 else it } else c.hdg.toDouble()
                p.cmdHdg = h; p.turnDir = c.dir; p.ownIntercept = false; p.noInterceptCalled = false; p.sid = null
                val turn = Phrase.turn(c.dir)
                if (variedReadbacks && turn.isEmpty() && rnd.nextInt(3) == 0) "turning ${if (norm360(h - p.hdg) < 180) "right" else "left"} ${Phrase.heading(h)}"
                else turn + Phrase.heading(h)
            }
            is Cmd.Altitude -> {
                val ft = if (misheard) c.ft + (if (rnd.nextBoolean()) 1000 else -1000) else c.ft
                val verb = if (ft > p.alt) "climb" else "descend"
                p.cmdAlt = ft.toDouble(); p.altAssigned = true; p.levelReported = false
                p.viaStar = false   // an explicit level cancels the STAR's altitude constraints
                val lv = Phrase.level(ft.toDouble())
                if (!variedReadbacks) "$verb $lv" else when (rnd.nextInt(4)) {
                    0 -> "${verb}ing $lv"; 1 -> "$verb and maintain $lv"; 2 -> "$lv, ${verb}ing"; else -> "$verb $lv"
                }
            }
            is Cmd.Speed -> {
                p.cmdIas = c.kt.toDouble(); p.speedAssigned = true
                val sp = Phrase.speed(c.kt.toDouble())
                if (variedReadbacks && rnd.nextInt(3) == 0) "${if (c.kt < p.ias) "reducing" else "increasing"} $sp" else "speed $sp"
            }
            is Cmd.Direct -> {
                p.route.clear(); c.then.forEach { p.route += air.fix(it)!! }
                "direct " + (listOf(c.fix) + c.then).joinToString(" then ") { spokenFix(it) }
            }
            is Cmd.Ils -> {
                // leaving own navigation: keep the present heading until vectored
                if (phaseBefore == Phase.DIRECT) { p.cmdHdg = p.hdg; p.turnDir = null }
                val high = phaseBefore != Phase.ON_STAR && p.phase != Phase.APPROACH_TRANSITION && c.via == null && cmds.none { it is Cmd.Altitude } &&
                    air.runway(c.runway)?.let { aboveGlidePath(p, it) > HIGH_FT } == true
                // flying a published procedure (an explicit or implied transition): descend and slow down as published
                val onProcedure = p.phase == Phase.APPROACH_TRANSITION || p.phase == Phase.ON_STAR
                if (c.via != null || onProcedure && cmds.none { it is Cmd.Altitude }) {
                    p.altAssigned = false; p.speedAssigned = false
                }
                if (c.via != null) {
                    p.approachName = "ILS ${c.runway} via ${c.via}"
                } else p.approachName = "ILS ${c.runway}"
                "cleared ILS approach ${Phrase.runway(c.runway)}" + (if (c.via != null) " via ${spokenFix(c.via)}" else if (phaseBefore == Phase.ON_STAR) " via the STAR" else "") +
                    if (high) ", request descent" else ""
            }
            is Cmd.Visual -> {
                p.route.clear(); p.altAssigned = false; p.levelReported = true; p.fieldInSight = true
                p.approachName = "Visual ${p.fsm.rwy!!.id}"
                "cleared visual approach ${Phrase.runway(p.fsm.rwy!!.id)}"
            }
            Cmd.GoAround -> "going around"
            Cmd.Handoff -> "contact ${air.def.towerCall} ${air.towerFreqSpoken(p.fsm.rwy?.id ?: p.expectedRunway)}, good day"
            is Cmd.Orbit -> "orbit ${if (c.dir == 'L') "left" else "right"}" + when (c.count) {
                null -> ", continue orbiting until advised"; 1 -> ""; else -> ", ${Phrase.digits(c.count.toString())} orbits"
            }
            is Cmd.Hold -> { p.route.clear(); "holding at ${spokenFix(c.fix)} as published" }
            is Cmd.Deviation -> {
                p.devResumeFix = if (phaseBefore == Phase.ON_STAR) p.fsm.star.legs[p.fsm.leg].fix else p.fsm.fix ?: p.devResumeFix
                p.devStart = simTime; p.devRequest = null; p.route.clear()
                "deviating ${Phrase.digits(p.devDeg.toString())} degrees ${if (p.devDir == 'L') "left" else "right"}, will report clear of weather"
            }
            is Cmd.Report, is Cmd.Expect, is Cmd.Ack, is Cmd.DescendVia, is Cmd.ClimbVia, is Cmd.Refuse, Cmd.Approve, Cmd.NoSpeedRestriction, Cmd.ResumeNormalSpeed, is TowerCmd -> ""
            is Cmd.Star -> { p.route.clear(); "${Phrase.procedure(p.fsm.star.name)} arrival, next ${spokenFix(p.fsm.legFix.name)}" }
            Cmd.ResumeStar -> "resuming ${p.fsm.star.name.let { n -> n.substringBefore(' ') + " " + Phrase.digits(n.substringAfter(' ')) + " " + n.last().let(::phonetic) }} arrival, next ${p.fsm.legFix.name}"
        }
    }
    // an instruction answers the plane's pending request
    if (refusal == null && negativeReply == null && cmds.any { it !is Cmd.Ack && it !is Cmd.Report && it !is Cmd.Refuse }) p.fsm.process(RequestGrantedEvent)
    val event = entered(p, before)
    if (p.phase == Phase.GO_AROUND && before != Phase.GO_AROUND) parts += "${Phrase.heading(p.cmdHdg)}, climb ${Phrase.level(p.cmdAlt)}"
    refusal?.let { parts += "unable $it" }
    negativeReply?.let { parts += it }
    // a pure information request is answered callsign first: "Thai tree five zero, maintaining …"
    if (cmds.all { it is Cmd.Report }) return "${Phrase.callsign(p)}, ${parts.joinToString(", ")}" to event
    return parts.joinToString(", ").replaceFirstChar { it.uppercase() } + ", ${Phrase.callsign(p)}" to event
}

/** Index of [f] among the legs the plane has not flown yet, if the plane is on its STAR. */
fun starLegOf(p: Plane, f: Fix): Int? =
    if (p.phase != Phase.ON_STAR) null
    else p.fsm.star.legs.indexOfFirst { it.fix === f }.takeIf { it >= p.fsm.leg }

/** The STAR leg to rejoin: the nearest fix not yet passed. */
fun rejoinLeg(p: Plane): Int =
    p.fsm.star.legs.indices.drop(p.fsm.leg).minByOrNull { (p.fsm.star.legs[it].fix.pos - p.pos).len() } ?: p.fsm.leg

private val PHONETIC = listOf("Alfa", "Bravo", "Charlie", "Delta", "Echo", "Foxtrot", "Golf", "Hotel", "India", "Juliett", "Kilo", "Lima", "Mike",
    "November", "Oscar", "Papa", "Quebec", "Romeo", "Sierra", "Tango", "Uniform", "Victor", "Whiskey", "X-ray", "Yankee", "Zulu").associateBy { it[0] }
fun phonetic(c: Char) = PHONETIC[c.uppercaseChar()] ?: c.toString()

private val CARDINAL = listOf("north", "north-east", "east", "south-east", "south", "south-west", "west", "north-west")

/** The pilot's answer to an information request, in ICAO phraseology. */
fun Sim.report(p: Plane, kind: ReportKind): String {
    val star = p.fsm.star.name.let { n -> "${n.substringBefore(' ')} ${Phrase.digits(n.substringAfter(' '))} ${phonetic(n.last())} arrival" }
    return when (kind) {
        ReportKind.LEVEL -> {
            val moving = abs(p.alt - p.cmdAlt) > 50 && p.phase != Phase.ON_GLIDESLOPE
            val now = (if (moving) "passing " else "maintaining ") + Phrase.level(p.alt)
            if (!moving) now else now + ", ${if (p.cmdAlt > p.alt) "climbing" else "descending"} ${Phrase.level(p.cmdAlt)}"
        }
        ReportKind.HEADING -> Phrase.heading(p.hdg)
        ReportKind.SPEED -> Phrase.speed(p.ias)
        ReportKind.POSITION -> {
            val r = p.fsm.rwy
            if (p.phase.onLocaliser && r != null) "${Phrase.digits(p.ilsGeometry(r).first.roundToInt())} miles final ${Phrase.runway(r.id)}"
            else "${Phrase.digits(p.pos.len().roundToInt())} miles ${CARDINAL[((p.pos.bearing() + 22.5) / 45).toInt() % 8]} of ${air.def.city}"
        }
        ReportKind.ESTABLISHED -> if (p.phase.onLocaliser) "established localiser ${Phrase.runway(p.fsm.rwy!!.id)}" else "negative, not established"
        ReportKind.STAR -> "$star, next ${p.fsm.legFix.name}"
        ReportKind.FIELD_IN_SIGHT -> if (p.fieldInSight || fieldVisible(p)) { p.fieldInSight = true; "field in sight" }
            else { p.fieldReportDue = true; "negative, field not in sight, will report" }
        ReportKind.INTENTIONS -> when (p.phase) {
            Phase.ON_STAR -> "continuing the $star, expecting ILS ${Phrase.runway(p.expectedRunway)}"
            Phase.GO_AROUND -> "request vectors for another ILS approach"
            else -> "request vectors for the ILS ${Phrase.runway(p.fsm.rwy?.id ?: p.expectedRunway)}"
        }
    }
}

private const val HIGH_FT = 2000.0
private const val TOO_HIGH_FT = 5000.0

/** Feet above the glide path at the plane's distance from the threshold. */
fun aboveGlidePath(p: Plane, r: Runway): Double = p.alt - (r.elevationFt + p.ilsGeometry(r).first.coerceAtLeast(0.0) * GS_FT_PER_NM)

/** "KK801" → "KK eight zero one"; names stay as written. */
fun spokenFix(name: String): String {
    val letters = name.takeWhile { it.isLetter() }
    val digits = name.drop(letters.length)
    return if (digits.isEmpty()) name else "$letters ${Phrase.digits(digits)}"
}

/** "the PUGER three juliett arrival" */
fun spokenStar(p: Plane): String = p.fsm.star.name.let { n ->
    "the ${n.substringBefore(' ')} ${Phrase.digits(n.substringAfter(' '))} ${phonetic(n.last()).lowercase()} arrival"
}

/**
 * Where a plane joins a STAR: the leg whose segment it is closest to, flying on to that segment's end fix.
 * Before the first segment (or nearest the entry fix) it goes to the entry, so a plane short of KAKAK
 * flies to KAKAK first instead of cutting to a later fix that happens to be nearer.
 */
internal fun joinLeg(s: Star, pos: Vec): Int {
    var best = 0
    var bestD = (s.legs[0].fix.pos - pos).len()
    for (j in 1 until s.legs.size) {
        val a = s.legs[j - 1].fix.pos; val b = s.legs[j].fix.pos
        val ab = b - a; val l2 = ab.x * ab.x + ab.y * ab.y
        if (l2 == 0.0) continue
        val t = ((pos.x - a.x) * ab.x + (pos.y - a.y) * ab.y) / l2
        if (t <= 0.0) continue // not past the segment's start: that start fix comes first
        val q = if (t >= 1.0) b else Vec(a.x + ab.x * t, a.y + ab.y * t)
        val d = (q - pos).len()
        if (d < bestD) { bestD = d; best = j }
    }
    return best
}
