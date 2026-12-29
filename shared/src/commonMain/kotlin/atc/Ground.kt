package atc

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.abs

@Serializable data class GroundRunwayDef(val ref: String? = null, val line: List<List<Double>>)
@Serializable data class StandDef(val ref: String, val lat: Double, val lon: Double, val terminal: String, val node: String, val refInferred: Boolean = false)
@Serializable data class OutlineDef(val name: String, val group: String, val outline: List<List<Double>>)
@Serializable data class GroundDef(
    val attribution: String,
    val nodes: Map<String, List<Double>>,
    val edges: List<List<String>>,
    val runways: List<GroundRunwayDef>,
    val exits: List<String>,
    val stands: List<StandDef>,
    val terminals: List<OutlineDef>,
    val aprons: List<List<List<Double>>>,
    /** Airline ICAO → terminal group; "_default" for the rest. */
    val airlineTerminals: Map<String, String>,
)

class Stand(val ref: String, val pos: Vec, val terminal: String, val node: String)

/** The airport's taxiway graph (from OSM, airports/<icao>/ground.json) and the stands. */
class Ground(val def: GroundDef, val air: Airspace) {
    val pos: Map<String, Vec> = def.nodes.mapValues { (_, v) -> air.toVec(v[0], v[1]) }
    private val adj: Map<String, List<String>> = buildMap<String, MutableList<String>> {
        for (e in def.edges) { getOrPut(e[0]) { mutableListOf() } += e[1]; getOrPut(e[1]) { mutableListOf() } += e[0] }
    }
    val stands = def.stands.map { Stand(it.ref, air.toVec(it.lat, it.lon), it.terminal, it.node) }

    fun terminalFor(callsign: String) = def.airlineTerminals[callsign.takeWhile { it.isLetter() }] ?: def.airlineTerminals["_default"] ?: "T1"

    /** Runway length in NM, from the navdata threshold and end. */
    fun lengthNm(r: Runway): Double = air.def.runways.first { it.id == r.id }.let { (air.toVec(it.endLat, it.endLon) - r.thr).len() }

    /** Exit nodes on [r]'s centreline with their distance from the threshold. */
    fun exits(r: Runway): List<Pair<String, Double>> {
        val u = unit(r.course); val len = lengthNm(r)
        return def.exits.mapNotNull { id ->
            val d = pos.getValue(id) - r.thr
            val along = d.x * u.x + d.y * u.y; val cross = abs(d.x * u.y - d.y * u.x)
            if (cross < 0.03 && along in 0.0..len) id to along else null
        }.sortedBy { it.second }
    }

    /**
     * The exit a landing aircraft bound for [to] takes, as its distance along [r] and the taxi route from it: the first one
     * at least [minRollNm] down the runway whose route leads forward off it, not back along a rapid exit built for the
     * opposite direction; else [exitFor].
     */
    fun arrivalRoute(r: Runway, minRollNm: Double, to: String): Pair<Double, List<String>>? {
        for ((exit, along) in exits(r)) {
            if (along < minRollNm) continue
            val nodes = path(exit, to) ?: continue
            if (exitAngle(r, nodes) <= 100) return along to nodes
        }
        return exitFor(r, minRollNm)?.let { (exit, along) -> path(exit, to)?.let { along to it } }
    }

    /** The turn off [r] onto the first leg of the taxi route [nodes], degrees. */
    fun exitAngle(r: Runway, nodes: List<String>): Double =
        if (nodes.size < 2) 90.0 else abs(angleDiff((pos.getValue(nodes[1]) - pos.getValue(nodes[0])).bearing(), r.course))

    /** The first exit at least [minRollNm] down the runway (else the last one). */
    fun exitFor(r: Runway, minRollNm: Double): Pair<String, Double>? = exits(r).let { l -> l.firstOrNull { it.second >= minRollNm } ?: l.lastOrNull() }

    /** Shortest path along taxiways (A*), as node ids. */
    fun path(from: String, to: String): List<String>? {
        val goal = pos[to] ?: return null
        val g = mutableMapOf(from to 0.0); val came = mutableMapOf<String, String>()
        val open = MinHeap<String>()
        open.add(from, (pos.getValue(from) - goal).len())
        val closed = mutableSetOf<String>()
        while (open.isNotEmpty()) {
            val n = open.poll()
            if (n == to) return generateSequence(n) { came[it] }.toList().reversed()
            if (!closed.add(n)) continue
            for (m in adj[n].orEmpty()) {
                val c = g.getValue(n) + (pos.getValue(m) - pos.getValue(n)).len()
                if (c < (g[m] ?: Double.MAX_VALUE)) { g[m] = c; came[m] = n; open.add(m, c + (pos.getValue(m) - goal).len()) }
            }
        }
        return null
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        fun shared(air: Airspace): Ground? = air.ground
        fun load(air: Airspace): Ground? = AirportSource.text("airports/${air.def.icao}/ground.json")?.let { Ground(json.decodeFromString(it), air) }
    }
}


/** A landed aircraft rolling out, taxiing to its stand and parked. */
/** The taxi-in route and timing; the stage itself is the plane machine's ground region. */
class GroundMove(val fsm: PlaneFsm, val rwy: Runway, val exitAlong: Double, val path: ArrayDeque<Vec>, val stand: Stand, val rapidExit: Boolean = false) {
    val stage get() = fsm.ground
    var parkedAt = 0.0
    var vacated = false
}

/** Per flight, for scoring and the debrief. */
class FlightStats {
    var trackNm = 0.0
    var nominalNm: Double? = null
    var levelOffs = 0
    var levelSince: Double? = null
    var levelCounted = false
    var delayS = 0.0
    var delayExcused = false
    var instructions = 0
}

enum class TaxiOutStage { STAND, TAXI_OUT, HOLDING, LINEUP, TAKEOFF }

/** A departure before take-off: its stand, the taxi route to the holding point of [rwy], and where it lines up. */
class TaxiOut(val rwy: Runway, val stand: Stand, val path: ArrayDeque<Vec>, val lineUp: Vec, val readyAt: Double) {
    var stage = TaxiOutStage.STAND
    /** When it reached the holding point. */
    var holdingSince = 0.0
}

/** A small binary min-heap of keys by priority (A* open set). */
internal class MinHeap<T> {
    private val keys = ArrayList<T>(); private val pri = ArrayList<Double>()
    fun isNotEmpty() = keys.isNotEmpty()
    fun add(k: T, p: Double) {
        keys += k; pri += p
        var i = keys.lastIndex
        while (i > 0) { val up = (i - 1) / 2; if (pri[up] <= pri[i]) break; swap(i, up); i = up }
    }
    fun poll(): T {
        val top = keys[0]
        val last = keys.lastIndex
        swap(0, last); keys.removeAt(last); pri.removeAt(last)
        var i = 0
        while (true) {
            val l = 2 * i + 1; val r = l + 1; var m = i
            if (l < keys.size && pri[l] < pri[m]) m = l
            if (r < keys.size && pri[r] < pri[m]) m = r
            if (m == i) break
            swap(i, m); i = m
        }
        return top
    }
    private fun swap(a: Int, b: Int) { val k = keys[a]; keys[a] = keys[b]; keys[b] = k; val p = pri[a]; pri[a] = pri[b]; pri[b] = p }
}
