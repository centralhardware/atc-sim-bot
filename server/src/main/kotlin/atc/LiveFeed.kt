package atc

import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * The shared poller: one adsb.lol request every [periodS] for all sessions at an airport, and its METAR every 10 minutes.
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
                    get("https://aviationweather.gov/api/data/metar?ids=${air.def.icao}&format=json")?.let { b -> runCatching { LiveParse.metar(b) }.getOrNull()?.let { lastMetar = it } }
                    nextMetar = System.currentTimeMillis() + 600_000
                }
                Thread.sleep(periodS * 1000)
            }
        }, "live-feed").apply { isDaemon = true }.start()
    }

    companion object {
        private val feeds = mutableMapOf<String, LiveFeed>()
        /** One poller per airport, started by its first live session. */
        @Synchronized fun shared(icao: String) = feeds.getOrPut(icao) { LiveFeed(Airspace.load(icao)) }
    }
}
