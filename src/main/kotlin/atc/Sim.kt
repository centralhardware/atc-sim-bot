package atc

import kotlin.math.*
import kotlin.random.Random

const val GS_FT_PER_NM = 318.4 // 3° glideslope
const val SECTOR_NM = 60.0
const val LATERAL_SEP_NM = 3.0
const val VERTICAL_SEP_FT = 1000.0
const val TRANSITION_ALT = 11000

enum class Status { AIRBORNE, LANDED, LEFT }

class Plane(
    val callsign: String, val telephony: String, val type: TypeDef,
    var pos: Vec, var alt: Double, var hdg: Double, var ias: Double,
) {
    var tgtHdg = hdg
    var turnDir: Char? = null
    var tgtAlt = alt
    var tgtIas = ias
    var dct: Fix? = null
    var ils: Runway? = null
    var locEst = false
    var gsEst = false
    var handedOff = false
    var status = Status.AIRBORNE
    var vs = 0.0 // ft/min, for the trend arrow
    var topicId: Long? = null

    fun clearApproach() { ils = null; locEst = false; gsEst = false }

    /** Distance before the threshold along the approach course, and cross-track (positive = right of centreline). */
    fun ilsGeometry(r: Runway): Pair<Double, Double> {
        val rel = pos - r.thr
        val u = unit(r.course)
        val along = -(rel.x * u.x + rel.y * u.y)
        val xt = rel.x * u.y - rel.y * u.x
        return along to xt
    }
}

fun altLabel(ft: Double): String {
    val h = (ft / 100).roundToInt()
    return if (ft >= TRANSITION_ALT) "FL%03d".format(h) else "A%03d".format(h)
}

/** Events the bot turns into Telegram messages. */
sealed interface Event {
    val plane: Plane
    data class Spawned(override val plane: Plane, val fix: String) : Event
    data class Landed(override val plane: Plane, val runway: String, val points: Int) : Event
    data class WentAround(override val plane: Plane, val reason: String) : Event
    data class LeftSector(override val plane: Plane) : Event
    data class Established(override val plane: Plane, val runway: String) : Event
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

    fun active() = planes.filter { it.status == Status.AIRBORNE }
    fun find(cs: String) = active().firstOrNull { it.callsign.equals(cs, ignoreCase = true) }

    fun note(s: String) { log.addFirst(s); while (log.size > 4) log.removeLast() }

    fun spawn(): Plane? {
        if (active().size >= 8) return null
        val entries = air.fixes.filter { it.entry }
        val fix = entries.filter { f -> active().none { (it.pos - f.pos).len() < 8 } }.randomOrNull(rnd) ?: return null
        val airline = air.def.airlines.flatMap { a -> List(a.weight) { a } }.random(rnd)
        val type = air.types.getValue(airline.types.random(rnd))
        var cs: String
        do { cs = airline.icao + rnd.nextInt(1, 2999) } while (planes.any { it.callsign == cs })
        val alt = (rnd.nextInt(10, 16) * 1000).toDouble()
        val p = Plane(cs, airline.telephony, type, fix.pos, alt, (Vec(0.0, 0.0) - fix.pos).bearing(), 280.0)
        p.dct = air.fix("VKL")
        planes += p
        return p
    }

    fun tick(dt: Double): List<Event> {
        val ev = mutableListOf<Event>()
        simTime += dt
        if (simTime >= nextSpawn) {
            spawn()?.let { ev += Event.Spawned(it, nearestFix(it.pos)) }
            nextSpawn = simTime + rnd.nextInt(120, 241)
        }
        for (p in active()) step(p, dt, ev)
        checkSeparation(ev)
        return ev
    }

    private fun nearestFix(v: Vec) = air.fixes.minBy { (it.pos - v).len() }.name

    fun step(p: Plane, dt: Double, ev: MutableList<Event>) {
        val r = p.ils
        if (r != null) {
            val (along, xt) = p.ilsGeometry(r)
            val gsAlt = r.elevationFt + along * GS_FT_PER_NM
            if (!p.locEst && along in 0.5..25.0 && abs(xt) < 0.6 && abs(angleDiff(p.hdg, r.course)) < 60) {
                p.locEst = true; p.dct = null; p.turnDir = null
                ev += Event.Established(p, r.id)
            }
            if (p.locEst) {
                p.tgtHdg = norm360(r.course - (xt * 60).coerceIn(-30.0, 30.0))
                if (!p.gsEst && p.alt <= gsAlt + 100) p.gsEst = true
                if (p.gsEst) p.tgtAlt = max(gsAlt, r.elevationFt.toDouble())
                p.tgtIas = if (along < 5) p.type.vapp.toDouble() else min(p.tgtIas, 180.0)
                if (along < 3 && p.alt > gsAlt + 500) { goAround(p, "unstable, too high"); ev += Event.WentAround(p, "unstable, too high"); return }
                if (along <= 0.05) {
                    if (p.gsEst && p.alt - r.elevationFt < 300) {
                        p.status = Status.LANDED
                        val pts = if (p.handedOff) 10 else 5
                        score += pts; landed++
                        note("${p.callsign} landed ${r.id} +$pts")
                        ev += Event.Landed(p, r.id, pts)
                        return
                    }
                    goAround(p, "not stabilised"); ev += Event.WentAround(p, "not stabilised"); return
                }
            }
        }
        p.dct?.let { f ->
            if ((f.pos - p.pos).len() < 1.5) p.dct = null else p.tgtHdg = (f.pos - p.pos).bearing()
        }

        // turn
        val step = 3.0 * dt
        val remaining = when (p.turnDir) {
            'R' -> norm360(p.tgtHdg - p.hdg)
            'L' -> -norm360(p.hdg - p.tgtHdg)
            else -> angleDiff(p.hdg, p.tgtHdg)
        }
        if (abs(remaining) <= step) { p.hdg = p.tgtHdg; p.turnDir = null }
        else p.hdg = norm360(p.hdg + sign(remaining) * step)
        // speed
        val dv = p.tgtIas - p.ias
        val acc = if (dv > 0) 1.5 else 1.0
        p.ias = if (abs(dv) <= acc * dt) p.tgtIas else p.ias + sign(dv) * acc * dt
        // altitude
        val dh = p.tgtAlt - p.alt
        val rate = if (dh > 0) p.type.climbFpm else if (p.gsEst) 1500 else p.type.descentFpm
        val maxDh = rate / 60.0 * dt
        val before = p.alt
        p.alt = if (abs(dh) <= maxDh) p.tgtAlt else p.alt + sign(dh) * maxDh
        p.vs = (p.alt - before) / dt * 60
        // move (TAS ≈ IAS + 2 % per 1000 ft)
        val tas = p.ias * (1 + p.alt / 1000 * 0.02)
        p.pos = p.pos + unit(p.hdg).let { Vec(it.x * tas * dt / 3600, it.y * tas * dt / 3600) }

        if (p.pos.len() > SECTOR_NM) {
            p.status = Status.LEFT; score -= 10
            note("${p.callsign} left the sector −10")
            ev += Event.LeftSector(p)
        }
    }

    fun goAround(p: Plane, reason: String) {
        val course = p.ils?.course ?: p.hdg
        p.clearApproach(); p.handedOff = false
        p.tgtHdg = course; p.turnDir = null; p.tgtAlt = 3000.0; p.tgtIas = 200.0; p.dct = null
        score -= 5
        note("${p.callsign} go-around ($reason) −5")
    }

    private fun checkSeparation(ev: MutableList<Event>) {
        val a = active()
        val now = mutableSetOf<Pair<String, String>>()
        for (i in a.indices) for (j in i + 1 until a.size) {
            val p = a[i]; val q = a[j]
            // independent parallel approaches are exempt
            if (p.locEst && q.locEst && p.ils?.id != q.ils?.id) continue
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

    fun renderScope(speed: Int): String {
        val sb = StringBuilder()
        sb.append("KUL APP  32L/32R  x$speed  T+${simTime.toInt() / 60}m\n")
        sb.append("CS       TYP  ALT   ↕ HDG SPD  DST/BRG  CLR\n")
        val conflicted = conflicts.flatMap { listOf(it.first, it.second) }.toSet()
        for (p in active().sortedBy { it.pos.len() }) {
            val trend = when { p.vs > 100 -> "↑"; p.vs < -100 -> "↓"; else -> " " }
            val clr = when {
                p.handedOff -> "TWR"
                p.gsEst -> "G${p.ils!!.id}"
                p.locEst -> "L${p.ils!!.id}"
                p.ils != null -> "I${p.ils!!.id}"
                p.dct != null -> p.dct!!.name
                else -> "H%03d".format(p.tgtHdg.roundToInt())
            }
            val mark = if (p.callsign in conflicted) "!" else " "
            sb.append("%s%-7s %-4s %-5s %s %03d %3d %4.1f/%03d %s\n".format(
                mark, p.callsign, p.type.code, altLabel(p.alt), trend,
                p.hdg.roundToInt().let { if (it == 0) 360 else it }, p.ias.roundToInt(),
                p.pos.len(), p.pos.bearing().roundToInt(), clr))
        }
        if (active().isEmpty()) sb.append("  (no traffic)\n")
        if (conflicts.isNotEmpty()) sb.append("\n⚠ CONFLICT: " + conflicts.joinToString { "${it.first}/${it.second}" } + "\n")
        sb.append("\nScore $score · landed $landed\n")
        log.forEach { sb.append("· $it\n") }
        return sb.toString()
    }
}
