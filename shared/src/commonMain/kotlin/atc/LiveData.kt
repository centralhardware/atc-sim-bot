package atc

import kotlinx.serialization.Serializable

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot

/** One aircraft from the ADS-B feed. [altFt] null = on the ground. */
@Serializable
data class LiveAc(
    val hex: String, val callsign: String, val type: String?, val reg: String?,
    val lat: Double, val lon: Double, val altFt: Double?, val gsKt: Double, val track: Double, val vsFpm: Double?,
)

@Serializable
data class LiveSnapshot(val at: Long, val aircraft: List<LiveAc>)

/**
 * The parts of a METAR the sim uses. [visM]/[ceilingFt] null = not reported (CAVOK / no BKN-OVC layer: fair weather);
 * [thunder]: TS at the station, [vicinity]: VCTS or CB/TCU clouds.
 */
@Serializable
data class Metar(
    val windFrom: Double?, val windKt: Double, val qnh: Int, val raw: String,
    val gustKt: Double? = null, val visM: Int? = null, val ceilingFt: Int? = null,
    val thunder: Boolean = false, val vicinity: Boolean = false,
) {
    companion object {
        private val GUST = Regex("""\b(?:\d{3}|VRB)\d{2,3}G(\d{2,3})KT\b""")
        private val VIS = Regex("""KT(?: \d{3}V\d{3})? (\d{4})\b""")
        private val CLOUD = Regex("""\b(FEW|SCT|BKN|OVC|VV)(\d{3})(CB|TCU)?\b""")
        private val TS = Regex("""(?:^| )[+-]?TS[A-Z]*\b""")
        private val VCTS = Regex("""\bVCTS\b""")

        /** The weather groups from the raw report (wind, QNH and text come from the JSON fields). */
        fun fromRaw(windFrom: Double?, windKt: Double, qnh: Int, raw: String): Metar {
            val body = raw.substringBefore(" TEMPO").substringBefore(" BECMG").substringBefore(" NOSIG")
            val clouds = CLOUD.findAll(body).toList()
            return Metar(windFrom, windKt, qnh, raw,
                gustKt = GUST.find(body)?.groupValues?.get(1)?.toDouble(),
                visM = if ("CAVOK" in body) null else VIS.find(body)?.groupValues?.get(1)?.toInt(),
                ceilingFt = clouds.filter { it.groupValues[1] in setOf("BKN", "OVC", "VV") }.minOfOrNull { it.groupValues[2].toInt() * 100 },
                thunder = TS.containsMatchIn(body),
                vicinity = VCTS.containsMatchIn(body) || clouds.any { it.groupValues[3].isNotEmpty() })
        }
    }
}

/** What a live session reads: the latest snapshot (null = feed down) and the METAR. */
interface LiveSource {
    fun snapshot(): LiveSnapshot?
    fun metar(): Metar? = null
    /** The route's two endpoints (ICAO) from the route database, if known (null = unknown or not looked up yet). */
    fun routeEndpoints(callsign: String): Set<String>? = null
    /** The route's origin (ICAO) from the route database, if known. */
    fun routeOrigin(callsign: String): String? = null
}

const val LIVE_RADIUS_NM = 150

/** GET /live: the feed for a browser's live session, with route data for the callsigns it asked about. */
@Serializable
data class LiveDto(
    val snapshot: LiveSnapshot? = null, val metar: Metar? = null, val status: String? = null,
    val endpoints: Map<String, List<String>> = emptyMap(), val origins: Map<String, String> = emptyMap(),
)

/** POST /nlu: the model's reading of a line the deterministic parsers could not read (null = say again). */
@Serializable
data class NluReply(val cmds: List<Cmd>? = null)

object LiveParse {
    private val json = Json { ignoreUnknownKeys = true }

    /** Parses an adsb.lol /v2 response. */
    fun adsb(body: String): LiveSnapshot {
        val o = json.parseToJsonElement(body).jsonObject
        val now = o["now"]?.jsonPrimitive?.doubleOrNull?.toLong() ?: nowMs()
        val ac = o["ac"]?.jsonArray.orEmpty().mapNotNull { e ->
            val a = e.jsonObject
            fun s(k: String) = a[k]?.jsonPrimitive?.contentOrNull
            fun d(k: String) = a[k]?.jsonPrimitive?.doubleOrNull
            val lat = d("lat") ?: return@mapNotNull null
            val lon = d("lon") ?: return@mapNotNull null
            val alt = if (s("alt_baro") == "ground") null else d("alt_baro") ?: return@mapNotNull null
            LiveAc(s("hex") ?: return@mapNotNull null, s("flight")?.trim().orEmpty(), s("t"), s("r"), lat, lon, alt,
                d("gs") ?: 0.0, d("track") ?: 0.0, d("baro_rate"))
        }
        return LiveSnapshot(now, ac)
    }

    /** Origin and destination ICAO from an adsbdb /v0/callsign response, or null. */
    fun routeEndpoints(body: String): Set<String>? = runCatching {
        val r = json.parseToJsonElement(body).jsonObject["response"]?.jsonObject?.get("flightroute")?.jsonObject ?: return null
        listOf("origin", "destination").mapNotNull { r[it]?.jsonObject?.get("icao_code")?.jsonPrimitive?.contentOrNull }.toSet().ifEmpty { null }
    }.getOrNull()

    /** The route's origin ICAO from an adsbdb /v0/callsign response, or null. */
    fun routeOrigin(body: String): String? = runCatching {
        json.parseToJsonElement(body).jsonObject["response"]?.jsonObject?.get("flightroute")?.jsonObject
            ?.get("origin")?.jsonObject?.get("icao_code")?.jsonPrimitive?.contentOrNull
    }.getOrNull()

    /** Parses an aviationweather.gov METAR JSON response. */
    fun metar(body: String): Metar? {
        val a = json.parseToJsonElement(body).jsonArray.firstOrNull()?.jsonObject ?: return null
        val wdir = a["wdir"]?.jsonPrimitive
        return Metar.fromRaw(wdir?.doubleOrNull, a["wspd"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
            a["altim"]?.jsonPrimitive?.doubleOrNull?.toInt() ?: 1013, a["rawOb"]?.jsonPrimitive?.contentOrNull.orEmpty())
    }
}

/** Live traffic classification around the airport, from real positions. */
class LiveTraffic(val air: Airspace) {
    fun pos(a: LiveAc) = air.toVec(a.lat, a.lon)
    fun distNm(a: LiveAc) = pos(a).len()

    /**
     * Airborne, inside the radius, tracking towards the airport and descending or below FL250, not climbing away.
     * A known route only vetoes: if neither endpoint is WMKK (the database sometimes stores routes reversed, so
     * either end counts), it is accepted only when the heuristic is overwhelming: low (below 10000 ft) and close.
     */
    fun isArrival(a: LiveAc, routeEndpoints: Set<String>? = null): Boolean {
        val inbound = heuristic(a)
        if (routeEndpoints == null || "WMKK" in routeEndpoints) return inbound
        return inbound && (a.altFt ?: 99999.0) < 10000 && distNm(a) < 40
    }

    private fun heuristic(a: LiveAc): Boolean {
        val alt = a.altFt ?: return false
        val p = pos(a); val d = p.len()
        if (d > LIVE_RADIUS_NM || d < 3 || a.gsKt < 120) return false
        val toAirport = deg(atan2(-p.x, -p.y)).let { (it + 360) % 360 }
        val off = abs(((a.track - toAirport + 540) % 360) - 180)
        if (off > 60) return false
        val vs = a.vsFpm ?: 0.0
        if (vs > 500) return false
        return vs < -300 || alt < 25000
    }

    /** Just airborne off the airport and climbing. */
    fun isDeparture(a: LiveAc): Boolean {
        val alt = a.altFt ?: return false
        return distNm(a) < 8 && alt < 4000 && (a.vsFpm ?: 0.0) > 500
    }
}

