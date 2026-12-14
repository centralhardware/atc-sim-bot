package atc

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot

/** One aircraft from the ADS-B feed. [altFt] null = on the ground. */
data class LiveAc(
    val hex: String, val callsign: String, val type: String?, val reg: String?,
    val lat: Double, val lon: Double, val altFt: Double?, val gsKt: Double, val track: Double, val vsFpm: Double?,
)

data class LiveSnapshot(val at: Long, val aircraft: List<LiveAc>)

/**
 * The parts of a METAR the sim uses. [visM]/[ceilingFt] null = not reported (CAVOK / no BKN-OVC layer: fair weather);
 * [thunder]: TS at the station, [vicinity]: VCTS or CB/TCU clouds.
 */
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

object LiveParse {
    private val json = Json { ignoreUnknownKeys = true }

    /** Parses an adsb.lol /v2 response. */
    fun adsb(body: String): LiveSnapshot {
        val o = json.parseToJsonElement(body).jsonObject
        val now = o["now"]?.jsonPrimitive?.doubleOrNull?.toLong() ?: System.currentTimeMillis()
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
        val toAirport = Math.toDegrees(atan2(-p.x, -p.y)).let { (it + 360) % 360 }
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

/**
 * The shared poller: one adsb.lol request every [periodS] for all sessions, and the WMKK METAR every 10 minutes.
 * Started by the first live session; requests carry an app-only User-Agent.
 */
class LiveFeed(private val air: Airspace, private val periodS: Long = 12) : LiveSource {
    @Volatile private var last: LiveSnapshot? = null
    @Volatile private var lastMetar: Metar? = null
    @Volatile var status: String = "starting"; private set
    @Volatile private var started = false
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

    override fun snapshot(): LiveSnapshot? {
        start()
        // a snapshot older than a minute means the feed is down
        return last?.takeIf { System.currentTimeMillis() - it.at < 60_000 }
    }

    override fun metar(): Metar? = lastMetar

    /** callsign → route endpoints (empty = the database has no route); filled by the poller, a few lookups per cycle. */
    private val routes = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()
    private val wanted = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private val origins = java.util.concurrent.ConcurrentHashMap<String, String>()

    override fun routeOrigin(callsign: String): String? = origins[callsign]

    override fun routeEndpoints(callsign: String): Set<String>? {
        if (callsign.isEmpty()) return null
        val r = routes[callsign]
        if (r == null && callsign !in wanted) wanted += callsign
        return r?.ifEmpty { null }
    }

    private fun lookupRoutes() {
        repeat(5) {
            val cs = wanted.poll() ?: return
            if (routes.containsKey(cs)) return@repeat
            val body = get("https://api.adsbdb.com/v0/callsign/$cs")
            routes[cs] = body?.let { LiveParse.routeEndpoints(it) }.orEmpty()
            body?.let { LiveParse.routeOrigin(it) }?.let { origins[cs] = it }
            Thread.sleep(1100)
        }
    }

    private fun get(url: String, feed: Boolean = false): String? = runCatching {
        val r = http.send(HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(15)).header("User-Agent", "atc-sim/1.0").build(),
            HttpResponse.BodyHandlers.ofString())
        if (r.statusCode() == 200) r.body() else { if (feed) status = "HTTP ${r.statusCode()}"; null }
    }.getOrElse { if (feed) status = it.javaClass.simpleName; null }

    @Synchronized private fun start() {
        if (started) return
        started = true
        Thread({
            var nextMetar = 0L
            while (true) {
                get("https://api.adsb.lol/v2/point/${air.def.arp.lat}/${air.def.arp.lon}/$LIVE_RADIUS_NM", feed = true)?.let { body ->
                    runCatching { LiveParse.adsb(body) }.onSuccess { last = it.copy(at = System.currentTimeMillis()); status = "ok" }
                        .onFailure { status = "bad data" }
                }
                lookupRoutes()
                if (System.currentTimeMillis() >= nextMetar) {
                    get("https://aviationweather.gov/api/data/metar?ids=WMKK&format=json")?.let { b -> runCatching { LiveParse.metar(b) }.getOrNull()?.let { lastMetar = it } }
                    nextMetar = System.currentTimeMillis() + 600_000
                }
                Thread.sleep(periodS * 1000)
            }
        }, "live-feed").apply { isDaemon = true }.start()
    }

    companion object {
        private var instance: LiveFeed? = null
        @Synchronized fun shared(air: Airspace) = instance ?: LiveFeed(air).also { instance = it }
    }
}
