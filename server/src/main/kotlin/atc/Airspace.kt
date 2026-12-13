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
)
@Serializable data class FixDef(val name: String, val lat: Double, val lon: Double, val entry: Boolean, val approximate: Boolean)
@Serializable data class TypeDef(
    val code: String, val vmin: Int, val vmax: Int, val vapp: Int,
    val climbFpm: Int, val descentFpm: Int, val heavy: Boolean,
)
/** Flight-number pattern: weighted [min, max, weight] ranges and the share with a letter suffix (AXM68K). */
@Serializable data class FlightNumbersDef(val ranges: List<List<Int>>, val suffixShare: Double = 0.0)
@Serializable data class AirlineDef(
    val icao: String, val telephony: String, val types: List<String>, val weight: Int,
    val origins: List<String> = emptyList(),
    val flightNumbers: FlightNumbersDef? = null,
)
@Serializable data class StarLegDef(val fix: String, val altFt: Int? = null, val speedKt: Int? = null)
@Serializable data class StarDef(val name: String, val entry: String, val runway: String, val legs: List<StarLegDef>)
@Serializable data class MissedDef(val altFt: Int, val fix: String, val holdInbound: Double)
@Serializable data class ApproachDef(
    val name: String, val runway: String, val transitions: Map<String, List<StarLegDef>>,
    val final: List<StarLegDef>, val missed: MissedDef,
)
@Serializable data class CoastlineDef(val lines: List<List<List<Double>>>)
@Serializable data class AirspaceDef(
    val arp: LatLon, val runways: List<RunwayDef>, val fixes: List<FixDef>,
    val types: List<TypeDef>, val airlines: List<AirlineDef>, val stars: List<StarDef> = emptyList(),
    val approaches: List<ApproachDef> = emptyList(), val sids: List<SidDef> = emptyList(),
)
@Serializable data class SidDef(val name: String, val runway: String, val legs: List<StarLegDef>)

/** Flat-earth NM coordinates around the ARP: x east, y north. Good enough inside 60 NM. */
data class Vec(val x: Double, val y: Double) {
    operator fun minus(o: Vec) = Vec(x - o.x, y - o.y)
    operator fun plus(o: Vec) = Vec(x + o.x, y + o.y)
    fun len() = hypot(x, y)
    /** True bearing of this vector, 0..360. */
    fun bearing() = norm360(Math.toDegrees(atan2(x, y)))
}

fun norm360(d: Double) = ((d % 360) + 360) % 360
/** Signed shortest difference to - from, in -180..180. */
fun angleDiff(from: Double, to: Double): Double { val d = norm360(to - from); return if (d > 180) d - 360 else d }
fun unit(bearing: Double) = Vec(sin(Math.toRadians(bearing)), cos(Math.toRadians(bearing)))

class Runway(val id: String, val thr: Vec, val course: Double, val elevationFt: Int, val active: Boolean)
class Fix(val name: String, val pos: Vec, val entry: Boolean)
class StarLeg(val fix: Fix, val altFt: Int?, val speedKt: Int?)
class Star(val name: String, val runway: String, val legs: List<StarLeg>) {
    val entry get() = legs.first().fix
}

/** An instrument approach: transitions from each IAF, the common final legs, and the missed approach with its hold. */
class Approach(
    val name: String, val runway: String, val transitions: Map<String, List<StarLeg>>, val final: List<StarLeg>,
    val missedFix: Fix, val missedAltFt: Int, val holdInbound: Double,
) {
    /** Legs flown when cleared "via [fix]": its transition plus the final, or the final from that fix on. */
    fun legsVia(fix: String): List<StarLeg>? =
        transitions[fix]?.let { it + final } ?: final.indexOfFirst { it.fix.name == fix }.takeIf { it >= 0 }?.let { final.drop(it) }
}

class Airspace(val def: AirspaceDef) {
    private val cosLat = cos(Math.toRadians(def.arp.lat))
    fun toVec(lat: Double, lon: Double) = Vec((lon - def.arp.lon) * 60 * cosLat, (lat - def.arp.lat) * 60)

    val runways = def.runways.map {
        val thr = toVec(it.lat, it.lon)
        // the published localiser course where there is one, else the runway's own bearing
        val toward = if (it.locLat != null && it.locLon != null) toVec(it.locLat, it.locLon) else toVec(it.endLat, it.endLon)
        Runway(it.id, thr, (toward - thr).bearing(), it.elevationFt, it.active)
    }
    val fixes = def.fixes.map { Fix(it.name, toVec(it.lat, it.lon), it.entry) }
    val types = def.types.associateBy { it.code }
    val stars = def.stars.map { sd -> Star(sd.name, sd.runway, sd.legs.map { StarLeg(fix(it.fix)!!, it.altFt, it.speedKt) }) }

    /** Departures: the same leg shape as a STAR; altitudes are "at or above" minimums. */
    val sids = def.sids.map { sd -> Star(sd.name, sd.runway, sd.legs.map { StarLeg(fix(it.fix)!!, it.altFt, it.speedKt) }) }

    val approaches = def.approaches.map { a ->
        fun legs(l: List<StarLegDef>) = l.map { StarLeg(fix(it.fix)!!, it.altFt, it.speedKt) }
        Approach(a.name, a.runway, a.transitions.mapValues { legs(it.value) }, legs(a.final), fix(a.missed.fix)!!, a.missed.altFt, a.missed.holdInbound)
    }

    fun approach(runway: String) = approaches.firstOrNull { it.runway == runway }
    fun runway(id: String) = runways.firstOrNull { it.id == id && it.active }
    fun fix(name: String) = fixes.firstOrNull { it.name == name }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** Video map coastline: polylines in NM around the ARP (see coastline.json for the source). */
        fun coastline(): List<List<List<Double>>> {
            val text = Airspace::class.java.getResource("/coastline.json")?.readText() ?: return emptyList()
            return json.decodeFromString<CoastlineDef>(text).lines
        }

        fun load(): Airspace {
            val text = Airspace::class.java.getResource("/airspace.json")!!.readText()
            return Airspace(json.decodeFromString(text))
        }
    }
}
