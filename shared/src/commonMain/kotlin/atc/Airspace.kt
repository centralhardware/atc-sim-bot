package atc

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.*

@Serializable data class LatLon(val lat: Double, val lon: Double)
@Serializable data class RunwayDef(
    val id: String, val lat: Double, val lon: Double, val elevationFt: Int,
    val endLat: Double, val endLon: Double, val active: Boolean,
    /** The localiser antenna (AD 2.19): the ILS course runs from the threshold through it. */
    val locLat: Double? = null, val locLon: Double? = null,
    /** Share of the generated departures off this runway; one may take departures without being in use for arrivals. */
    val departureShare: Double = 0.0,
)
/** What a runway is used for in the direction it is not flagged for in its [RunwayDef]. */
@Serializable data class RunwayUseDef(val active: Boolean, val departureShare: Double = 0.0)
@Serializable data class FixDef(val name: String, val lat: Double, val lon: Double, val entry: Boolean, val approximate: Boolean)
@Serializable data class TypeDef(
    val code: String, val vmin: Int, val vmax: Int, val vapp: Int,
    val climbFpm: Int, val descentFpm: Int, val heavy: Boolean,
)
/** Flight-number pattern: weighted [min, max, weight] ranges and the share with a letter suffix (AXM68K). */
@Serializable data class FlightNumbersDef(val ranges: List<List<Int>>, val suffixShare: Double = 0.0)
/** An origin/destination of generated traffic. */
@Serializable data class AirportDef(val icao: String, val iata: String, val city: String, val lat: Double, val lon: Double)
@Serializable data class AirlineDef(
    val icao: String, val telephony: String, val types: List<String>, val weight: Int,
    /** Where it flies to and from the airport: airport ICAO → relative weight. */
    val routes: Map<String, Int> = emptyMap(),
    val flightNumbers: FlightNumbersDef? = null,
)
@Serializable data class StarLegDef(val fix: String, val altFt: Int? = null, val speedKt: Int? = null)
@Serializable data class StarDef(val name: String, val entry: String, val runway: String, val legs: List<StarLegDef>)
@Serializable data class MissedDef(val altFt: Int, val fix: String, val holdInbound: Double, val holdTurn: String = "R")
@Serializable data class ApproachDef(
    val name: String, val runway: String, val transitions: Map<String, List<StarLegDef>>,
    val final: List<StarLegDef>, val missed: MissedDef,
)
@Serializable data class CoastlineDef(val lines: List<List<List<Double>>>)
/** An airport the sim can be played at (airports/index.json); its data is in airports/<icao>/. */
@Serializable data class AirportInfo(val icao: String, val iata: String, val city: String)
@Serializable data class AirspaceDef(
    val icao: String, val iata: String, val city: String,
    /** How the positions are called on the radio. */
    val approachCall: String, val departureCall: String, val towerCall: String,
    /** Tower frequency by runway id; "" for every other runway. */
    val towerFreqs: Map<String, String>,
    /** The track of the runways marked active in the data; the other direction is its reciprocal. */
    val primaryTrack: Double,
    /** The navdata source line for the credits. */
    val credit: String,
    val arp: LatLon, val runways: List<RunwayDef>, val fixes: List<FixDef>,
    val types: List<TypeDef>, val airlines: List<AirlineDef>, val stars: List<StarDef> = emptyList(),
    val approaches: List<ApproachDef> = emptyList(), val sids: List<SidDef> = emptyList(),
    val airports: List<AirportDef> = emptyList(), val holds: List<HoldDef> = emptyList(),
    /** Runways that exist but take no traffic: drawn on the scope as closed, unknown to the sim. Ends as [lat, lon]. */
    val closedRunways: List<GroundRunwayDef> = emptyList(),
    /** Runway use in the other direction, by runway id, where it isn't the mirror image (Dubai: arrivals on 30L, but 12L); empty: the mirror image. */
    val otherUse: Map<String, RunwayUseDef> = emptyMap(),
)
/** A published hold (ENR 3.6): inbound track, turn side, outbound leg time, level band and speed limit. */
@Serializable data class HoldDef(
    val fix: String, val inbound: Double, val turn: String = "R", val minutes: Double = 1.0,
    val minAltFt: Int? = null, val maxAltFt: Int? = null, val maxKt: Int? = null,
)
@Serializable data class SidDef(val name: String, val runway: String, val legs: List<StarLegDef>)

/** Flat-earth NM coordinates around the ARP: x east, y north. Good enough inside 60 NM. */
data class Vec(val x: Double, val y: Double) {
    operator fun minus(o: Vec) = Vec(x - o.x, y - o.y)
    operator fun plus(o: Vec) = Vec(x + o.x, y + o.y)
    fun len() = hypot(x, y)
    /** True bearing of this vector, 0..360. */
    fun bearing() = norm360(deg(atan2(x, y)))
}

fun norm360(d: Double) = ((d % 360) + 360) % 360
/** Signed shortest difference to - from, in -180..180. */
fun angleDiff(from: Double, to: Double): Double { val d = norm360(to - from); return if (d > 180) d - 360 else d }
fun unit(bearing: Double) = Vec(sin(rad(bearing)), cos(rad(bearing)))

/** Segments a1-a2 and b1-b2 properly cross. */
fun segmentsCross(a1: Vec, a2: Vec, b1: Vec, b2: Vec): Boolean {
    fun side(p: Vec, q: Vec, r: Vec) = (q.x - p.x) * (r.y - p.y) - (q.y - p.y) * (r.x - p.x)
    val d1 = side(b1, b2, a1); val d2 = side(b1, b2, a2); val d3 = side(a1, a2, b1); val d4 = side(a1, a2, b2)
    return (d1 > 0) != (d2 > 0) && (d3 > 0) != (d4 > 0)
}

class Runway(val id: String, val thr: Vec, val course: Double, val elevationFt: Int, val active: Boolean, val departureShare: Double = 0.0) {
    /** Departures take off here (an arrival runway may take some too). */
    val departures get() = departureShare > 0
}
class Fix(val name: String, val pos: Vec, val entry: Boolean)
class StarLeg(val fix: Fix, val altFt: Int?, val speedKt: Int?)
class Star(val name: String, val runway: String, val legs: List<StarLeg>) {
    val entry get() = legs.first().fix
}

/** An instrument approach: transitions from each IAF, the common final legs, and the missed approach with its hold. */
class Approach(
    val name: String, val runway: String, val transitions: Map<String, List<StarLeg>>, val final: List<StarLeg>,
    val missedFix: Fix, val missedAltFt: Int, val holdInbound: Double, val holdLeft: Boolean = false,
) {
    /** Legs flown when cleared "via [fix]": its transition plus the final, or the final from that fix on. */
    fun legsVia(fix: String): List<StarLeg>? =
        transitions[fix]?.let { it + final } ?: final.indexOfFirst { it.fix.name == fix }.takeIf { it >= 0 }?.let { final.drop(it) }
}

/** Sessions recorded before there was a choice were all here. */
const val DEFAULT_AIRPORT = "WMKK"

/** Where the airports' and scenarios' data (airports/…, scenarios/…) is read from: on the server what it loaded from its database (or the airport data migrations), in the browser what it fetched from the server. */
object AirportSource {
    var text: (String) -> String? = ::resourceText
}

class Airspace(val def: AirspaceDef) {
    private val cosLat = cos(rad(def.arp.lat))
    fun toVec(lat: Double, lon: Double) = Vec((lon - def.arp.lon) * 60 * cosLat, (lat - def.arp.lat) * 60)

    val runways = def.runways.map {
        val thr = toVec(it.lat, it.lon)
        // the published localiser course where there is one, else the runway's own bearing
        val toward = if (it.locLat != null && it.locLon != null) toVec(it.locLat, it.locLon) else toVec(it.endLat, it.endLon)
        Runway(it.id, thr, (toward - thr).bearing(), it.elevationFt, it.active, it.departureShare)
    }
    val fixes = def.fixes.map { Fix(it.name, toVec(it.lat, it.lon), it.entry) }
    val types = def.types.associateBy { it.code }
    /** Runways taking arrivals or departures: only their STARs and SIDs are flown (the data holds both directions). */
    private val inUse = def.runways.filter { it.active || it.departureShare > 0 }.map { it.id }.toSet()
    val stars = def.stars.filter { it.runway in inUse }.map { sd -> Star(sd.name, sd.runway, sd.legs.map { StarLeg(fix(it.fix)!!, it.altFt, it.speedKt) }) }

    /** Departures: the same leg shape as a STAR; altitudes are "at or above" minimums. */
    val sids = def.sids.filter { it.runway in inUse }.map { sd -> Star(sd.name, sd.runway, sd.legs.map { StarLeg(fix(it.fix)!!, it.altFt, it.speedKt) }) }

    val approaches = def.approaches.map { a ->
        fun legs(l: List<StarLegDef>) = l.map { StarLeg(fix(it.fix)!!, it.altFt, it.speedKt) }
        Approach(a.name, a.runway, a.transitions.mapValues { legs(it.value) }, legs(a.final), fix(a.missed.fix)!!, a.missed.altFt, a.missed.holdInbound, a.missed.holdTurn == "L")
    }

    fun approach(runway: String) = approaches.firstOrNull { it.runway == runway }
    fun runway(id: String) = runways.firstOrNull { it.id == id && it.active }
    fun fix(name: String) = fixes.firstOrNull { it.name == name }
    fun publishedHold(fix: String) = def.holds.firstOrNull { it.fix == fix }

    /** The two landing directions: that of the runways marked active in the data, and the other one. */
    val primaryTrack get() = def.primaryTrack
    val otherTrack = norm360(def.primaryTrack + 180)

    /** True when the runways in use are those of the other direction (KUL: 14L/14R/15, SIN: 20R/20C). */
    val otherFlow = runways.any { it.active && abs(angleDiff(it.course, def.primaryTrack)) > 90 }

    /** The runways of one direction, "32L/32R/33", for messages. */
    fun flowName(other: Boolean) = def.runways.map { it.id }.zip(runways).filter { (_, r) -> (abs(angleDiff(r.course, def.primaryTrack)) > 90) == other }
        .map { it.first }.sorted().joinToString("/")

    /** Wind [from] favours the other direction. */
    fun windFavoursOther(from: Double) = cos(rad(from - otherTrack)) > cos(rad(from - primaryTrack))

    /** Tower's frequency for [runway], spoken: "one one eight decimal eight". */
    fun towerFreqSpoken(runway: String?): String {
        val f = runway?.let { def.towerFreqs[it] } ?: def.towerFreqs[""] ?: def.towerFreqs.values.first()
        return f.split('.').joinToString(" decimal ") { Phrase.digits(it) }
    }

    /** This airspace with the runway direction for [other]: the published use of that direction, else each runway takes the in-use flags (arrivals, departure share) of its reciprocal. */
    fun withFlow(other: Boolean): Airspace {
        if (other == otherFlow) return this
        if (def.otherUse.isNotEmpty()) {
            val now = def.runways.filter { it.active || it.departureShare > 0 }.associate { it.id to RunwayUseDef(it.active, it.departureShare) }
            return Airspace(def.copy(otherUse = now, runways = def.runways.map { r -> def.otherUse[r.id].let { r.copy(active = it?.active ?: false, departureShare = it?.departureShare ?: 0.0) } }))
        }
        val byId = def.runways.associateBy { it.id }
        return Airspace(def.copy(runways = def.runways.map { r -> byId[reciprocal(r.id)]?.let { o -> r.copy(active = o.active, departureShare = o.departureShare) } ?: r }))
    }

    /** The airport's ground layout (taxiways, exits, stands), loaded once; null without data. */
    val ground: Ground? by lazy { Ground.load(this) }

    private val airports = def.airports.associateBy { it.icao }
    fun airport(icao: String) = airports[icao]
    /** "SIN" for WSSS; the ICAO code itself for an airport not in the table. */
    fun iata(icao: String) = airports[icao]?.iata ?: icao

    /** Great-circle initial bearing (true) from the ARP to [icao], or null if unknown. */
    fun bearingTo(icao: String): Double? = airports[icao]?.let { greatCircleBearing(def.arp.lat, def.arp.lon, it.lat, it.lon) }

    /** STARs by how well their entry fix lines up with [bearing] from the ARP, best first. */
    fun starsToward(bearing: Double): List<Star> = stars.sortedBy { abs(angleDiff(bearing, it.entry.pos.bearing())) }

    companion object {
        fun greatCircleBearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val p1 = rad(lat1); val p2 = rad(lat2); val dl = rad(lon2 - lon1)
            return norm360(deg(atan2(sin(dl) * cos(p2), cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl))))
        }

        private val json = Json { ignoreUnknownKeys = true }

        /** Video map coastline: polylines in NM around the ARP (see coastline.json for the source). */
        fun coastline(icao: String): List<List<List<Double>>> {
            val text = AirportSource.text("airports/$icao/coastline.json") ?: return emptyList()
            return json.decodeFromString<CoastlineDef>(text).lines
        }

        /** The airports to choose from, the default first. */
        val airports: List<AirportInfo> get() = json.decodeFromString(AirportSource.text("airports/index.json") ?: error("airports/index.json not loaded"))
        fun known(icao: String) = airports.any { it.icao == icao }

        /** An airport's airspace; the one place its data is read from. */
        fun load(icao: String = DEFAULT_AIRPORT): Airspace {
            val text = AirportSource.text("airports/$icao/airspace.json") ?: error("no airspace data for $icao")
            return Airspace(json.decodeFromString(text))
        }
    }
}

/** The other end of runway [id]: 32R → 14L, 33 → 15. */
fun reciprocal(id: String): String {
    val n = id.takeWhile { it.isDigit() }.toIntOrNull() ?: return id
    val m = (n + 18 - 1) % 36 + 1
    val side = when (id.drop(id.takeWhile { it.isDigit() }.length)) { "L" -> "R"; "R" -> "L"; "C" -> "C"; else -> "" }
    return m.toString().padStart(2, '0') + side
}
