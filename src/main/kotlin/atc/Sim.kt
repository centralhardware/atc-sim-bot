package atc

import kotlin.math.*
import kotlin.random.Random

const val GS_FT_PER_NM = 318.4 // 3° glideslope
const val SECTOR_NM = 60.0
const val LATERAL_SEP_NM = 3.0
const val VERTICAL_SEP_FT = 1000.0
const val TRANSITION_ALT = 11000
const val MISSED_APPROACH_ALT = 3000.0

class Plane(
    val callsign: String, val telephony: String, val type: TypeDef,
    var pos: Vec, var alt: Double, var hdg: Double, var ias: Double,
    initialFix: Fix,
) {
    val fsm = PlaneFsm(initialFix)
    val phase get() = fsm.phase
    // ATC-commanded targets; the state decides which of them the physics uses
    var cmdHdg = hdg
    var turnDir: Char? = null
    var cmdAlt = alt
    var cmdIas = ias
    var vs = 0.0 // ft/min, for the trend arrow
    var topicId: Long? = null

    /** Distance before the threshold along the approach course, and cross-track (positive = right of centreline). */
    fun ilsGeometry(r: Runway): Pair<Double, Double> {
        val rel = pos - r.thr
        val u = unit(r.course)
        return -(rel.x * u.x + rel.y * u.y) to (rel.x * u.y - rel.y * u.x)
    }
}

fun altLabel(ft: Double): String {
    val h = (ft / 100).roundToInt()
    return if (ft >= TRANSITION_ALT) "FL%03d".format(h) else "A%03d".format(h)
}

/** State changes the bot turns into Telegram messages. */
sealed interface Event {
    val plane: Plane
    data class Spawned(override val plane: Plane, val fix: String) : Event
    data class Changed(override val plane: Plane, val from: Phase, val to: Phase) : Event
    data class SepLoss(override val plane: Plane, val other: Plane) : Event
}

class Sim(val air: Airspace, val rnd: Random = Random.Default) {
    val planes = mutableListOf<Plane>()
    var score = 0
    var landed = 0
    var simTime = 0.0
    var nextSpawn = 0.0
    val conflicts = mutableSetOf<Pair<String, String>>()
    val log = ArrayDeque<String>()

    fun active() = planes.filter { !it.phase.terminal }
    fun find(cs: String) = active().firstOrNull { it.callsign.equals(cs, ignoreCase = true) }
    fun note(s: String) { log.addFirst(s); while (log.size > 4) log.removeLast() }

    fun spawn(): Plane? {
        if (active().size >= 8) return null
        val fix = air.fixes.filter { it.entry }
            .filter { f -> active().none { (it.pos - f.pos).len() < 8 } }.randomOrNull(rnd) ?: return null
        val airline = air.def.airlines.flatMap { a -> List(a.weight) { a } }.random(rnd)
        val type = air.types.getValue(airline.types.random(rnd))
        var cs: String
        do { cs = airline.icao + rnd.nextInt(1, 2999) } while (planes.any { it.callsign == cs })
        val alt = (rnd.nextInt(10, 16) * 1000).toDouble()
        val vkl = air.fix("VKL") ?: air.fixes.first()
        val p = Plane(cs, airline.telephony, type, fix.pos, alt, (vkl.pos - fix.pos).bearing(), 280.0, vkl)
        planes += p
        return p
    }

    fun tick(dt: Double): List<Event> {
        val ev = mutableListOf<Event>()
        simTime += dt
        if (simTime >= nextSpawn) {
            spawn()?.let { ev += Event.Spawned(it, air.fixes.minBy { f -> (f.pos - it.pos).len() }.name) }
            nextSpawn = simTime + rnd.nextInt(120, 241)
        }
        for (p in active()) {
            fly(p, dt)
            val before = p.phase
            p.fsm.process(Sensed(sense(p)))
            // reaching the fix or the missed-approach altitude: hold the present heading
            if (p.phase == Phase.VECTORED && before != Phase.VECTORED) { p.cmdHdg = p.hdg; p.turnDir = null }
            entered(p, before)?.let { ev += it }
        }
        checkSeparation(ev)
        return ev
    }

    /** Entry actions + scoring after the machine moved from [prev]. Returns an event if the phase changed. */
    fun entered(p: Plane, prev: Phase): Event? {
        val next = p.phase
        if (prev == next) return null
        when (next) {
            Phase.GO_AROUND -> {
                p.cmdHdg = p.fsm.rwy?.course ?: p.hdg; p.turnDir = null
                p.cmdAlt = MISSED_APPROACH_ALT; p.cmdIas = 200.0
                score -= 5; note("${p.callsign} go-around (${p.fsm.goAroundReason}) −5")
            }
            Phase.HANDED_OFF -> { score += 2; note("${p.callsign} to tower +2") }
            Phase.LANDED -> {
                val pts = if (prev == Phase.HANDED_OFF) 10 else 5
                score += pts; landed++; note("${p.callsign} landed ${p.fsm.rwy?.id} +$pts")
            }
            Phase.LEFT_SECTOR -> { score -= 10; note("${p.callsign} left the sector −10") }
            else -> {}
        }
        return Event.Changed(p, prev, next)
    }

    fun sense(p: Plane): Facts {
        val out = p.pos.len() > SECTOR_NM
        val ph = p.phase
        val fix = p.fsm.fix.takeIf { ph == Phase.DIRECT }
        val rwy = p.fsm.rwy.takeIf { ph in setOf(Phase.CLEARED, Phase.INTERCEPTING) || ph.onLocaliser }
        if (rwy == null) return Facts(
            outOfSector = out,
            fixReached = fix != null && (fix.pos - p.pos).len() < 1.5,
            missedApproachAltReached = ph == Phase.GO_AROUND && p.alt >= MISSED_APPROACH_ALT - 50,
        )
        val (along, xt) = p.ilsGeometry(rwy)
        val gsAlt = rwy.elevationFt + along * GS_FT_PER_NM
        val converging = abs(angleDiff(p.hdg, rwy.course)) < 90 &&
            (xt == 0.0 || sign(angleDiff(rwy.course, p.hdg)) != sign(xt) || abs(xt) < 0.6)
        return Facts(
            outOfSector = out,
            inInterceptZone = along in 0.5..25.0 && abs(xt) < 4 && converging,
            locCapture = along in 0.5..25.0 && abs(xt) < 0.6 && abs(angleDiff(p.hdg, rwy.course)) < 60,
            gsCapture = p.alt <= gsAlt + 100,
            unstable = ph.onLocaliser && along < 3 && p.alt > gsAlt + 500,
            atThreshold = ph.onLocaliser && along <= 0.05,
            lowEnough = p.alt - rwy.elevationFt < 300,
        )
    }

    /** Physics: derive targets from the state, then move. */
    fun fly(p: Plane, dt: Double) {
        val ph = p.phase
        var tgtHdg = p.cmdHdg
        var tgtAlt = p.cmdAlt
        var tgtIas = p.cmdIas
        var turnDir = p.turnDir
        var descentFpm = p.type.descentFpm.toDouble()
        val fix = p.fsm.fix
        val r = p.fsm.rwy
        when {
            (ph == Phase.INBOUND || ph == Phase.DIRECT) && fix != null -> { tgtHdg = (fix.pos - p.pos).bearing(); turnDir = null }
            ph.onLocaliser && r != null -> {
                val (along, xt) = p.ilsGeometry(r)
                tgtHdg = norm360(r.course - (xt * 60).coerceIn(-30.0, 30.0)); turnDir = null
                if (p.fsm.onGs) { tgtAlt = max(r.elevationFt + along * GS_FT_PER_NM, r.elevationFt.toDouble()); descentFpm = 1500.0 }
                else if (ph == Phase.HANDED_OFF) tgtAlt = min(p.cmdAlt, p.alt)
                tgtIas = if (along < 5) p.type.vapp.toDouble() else min(p.cmdIas, 180.0)
            }
            else -> {}
        }
        // turn: 3°/s standard rate, in the commanded direction if any
        val step = 3.0 * dt
        val remaining = when (turnDir) {
            'R' -> norm360(tgtHdg - p.hdg)
            'L' -> -norm360(p.hdg - tgtHdg)
            else -> angleDiff(p.hdg, tgtHdg)
        }
        if (abs(remaining) <= step) { p.hdg = tgtHdg; p.turnDir = null }
        else p.hdg = norm360(p.hdg + sign(remaining) * step)
        // speed
        val dv = tgtIas - p.ias
        val acc = if (dv > 0) 1.5 else 1.0
        p.ias = if (abs(dv) <= acc * dt) tgtIas else p.ias + sign(dv) * acc * dt
        // altitude
        val dh = tgtAlt - p.alt
        val maxDh = (if (dh > 0) p.type.climbFpm.toDouble() else descentFpm) / 60.0 * dt
        val before = p.alt
        p.alt = if (abs(dh) <= maxDh) tgtAlt else p.alt + sign(dh) * maxDh
        p.vs = (p.alt - before) / dt * 60
        // move (TAS ≈ IAS + 2 % per 1000 ft)
        val nm = p.ias * (1 + p.alt / 1000 * 0.02) * dt / 3600
        p.pos = p.pos + unit(p.hdg).let { Vec(it.x * nm, it.y * nm) }
    }

    private fun checkSeparation(ev: MutableList<Event>) {
        val a = active()
        val now = mutableSetOf<Pair<String, String>>()
        for (i in a.indices) for (j in i + 1 until a.size) {
            val p = a[i]; val q = a[j]
            // independent parallel approaches are exempt
            if (p.phase.onLocaliser && q.phase.onLocaliser && p.fsm.rwy?.id != q.fsm.rwy?.id) continue
            if ((p.pos - q.pos).len() < LATERAL_SEP_NM && abs(p.alt - q.alt) < VERTICAL_SEP_FT - 1) {
                val key = listOf(p.callsign, q.callsign).sorted().let { it[0] to it[1] }
                now += key
                if (key !in conflicts) {
                    score -= 5
                    note("SEP LOSS ${key.first}/${key.second} −5")
                    ev += Event.SepLoss(p, q)
                }
            }
        }
        conflicts.retainAll(now); conflicts += now
    }

    fun stateLabel(p: Plane): String = when (p.phase) {
        Phase.INBOUND -> "INB"
        Phase.VECTORED -> "H%03d".format(p.cmdHdg.roundToInt())
        Phase.DIRECT -> p.fsm.fix?.name ?: "DCT"
        Phase.CLEARED -> "C${p.fsm.rwy?.id}"
        Phase.INTERCEPTING -> "I${p.fsm.rwy?.id}"
        Phase.ESTABLISHED -> "L${p.fsm.rwy?.id}"
        Phase.ON_GLIDESLOPE -> "G${p.fsm.rwy?.id}"
        Phase.HANDED_OFF -> "TWR"
        Phase.GO_AROUND -> "GA"
        Phase.LANDED -> "LND"
        Phase.LEFT_SECTOR -> "OUT"
    }

    fun renderScope(speed: Int): String {
        val sb = StringBuilder()
        sb.append("KUL APP  32L/32R  x$speed  T+${simTime.toInt() / 60}m\n")
        sb.append("CS       TYP  ALT   ↕ HDG SPD  DST/BRG  CLR\n")
        val conflicted = conflicts.flatMap { listOf(it.first, it.second) }.toSet()
        for (p in active().sortedBy { it.pos.len() }) {
            val trend = when { p.vs > 100 -> "↑"; p.vs < -100 -> "↓"; else -> " " }
            val mark = if (p.callsign in conflicted) "!" else " "
            sb.append("%s%-7s %-4s %-5s %s %03d %3d %4.1f/%03d %s\n".format(
                mark, p.callsign, p.type.code, altLabel(p.alt), trend,
                p.hdg.roundToInt().let { if (it == 0) 360 else it }, p.ias.roundToInt(),
                p.pos.len(), p.pos.bearing().roundToInt(), stateLabel(p)))
        }
        if (active().isEmpty()) sb.append("  (no traffic)\n")
        if (conflicts.isNotEmpty()) sb.append("\n⚠ CONFLICT: " + conflicts.joinToString { "${it.first}/${it.second}" } + "\n")
        sb.append("\nScore $score · landed $landed\n")
        log.forEach { sb.append("· $it\n") }
        return sb.toString()
    }
}
