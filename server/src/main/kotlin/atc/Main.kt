package atc

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.http.content.*
import io.ktor.server.http.content.*
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.autohead.*
import io.ktor.server.netty.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.*

private val HASHED = Regex("[0-9a-f]{16,}\\.(wasm|mjs|js)")

private const val FAVICON_SVG =
    "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 32 32'><rect width='32' height='32' rx='6' fill='#1c2631'/>" +
        "<circle cx='16' cy='16' r='11' fill='none' stroke='#55687c' stroke-width='1.5'/><circle cx='16' cy='16' r='5' fill='none' stroke='#55687c'/>" +
        "<rect x='19' y='8' width='4' height='4' fill='none' stroke='#e8f4ec' stroke-width='1.5'/></svg>"

private val CALLSIGN = Regex("[A-Z0-9]{2,8}")

/** The data files the browser's sim loads (everything else on the classpath stays private). */
val DATA_FILES = setOf(
    "airports/index.json",
    "airports/VHHH/airspace.json",
    "airports/VHHH/coastline.json",
    "airports/VHHH/ground.json",
    "airports/VTBS/airspace.json",
    "airports/VTBS/coastline.json",
    "airports/VTBS/ground.json",
    "airports/WMKK/airspace.json",
    "airports/WMKK/coastline.json",
    "airports/WMKK/ground.json",
    "airports/WSSS/airspace.json",
    "airports/WSSS/coastline.json",
    "airports/WSSS/ground.json",
    "nlu/vocab.json",
    "nlu/weights.json",
    "scenarios/index.json",
    "scenarios/emergency.json",
    "scenarios/endless.json",
    "scenarios/live.json",
    "scenarios/peak.json",
    "scenarios/quiet.json",
    "scenarios/real_kul_peak.json",
    "scenarios/storm.json",
    "scenarios/training.json",
)

private val apiJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = false }

fun Application.module(live: (String) -> LiveSource = { LiveFeed.shared(it) }, speech: () -> Speech? = { CachedSpeech.shared },
    history: () -> HistoryStore? = { DefaultHistory.store }, build: String = atc.protocol.BUILD_ID,
    auth: TelegramAuth? = TelegramAuth.fromEnv()) {
    install(AutoHeadResponse)
    // on-the-fly compression for what has no precompressed copy (static files are served from .gz below)
    install(Compression) {
        gzip { minimumSize(1024) }
        deflate { minimumSize(1024) }
    }
    routing {
        get("/health") { call.respondText("ok") }
        // the deployed build: an open page compares it with its own
        get("/version") { call.response.header(HttpHeaders.CacheControl, "no-store"); call.respondText(atc.protocol.BUILD_ID) }
        // ---- the browser's sim: its data, and what only the server has (voices, the live feeds) ----
        get("/data/{path...}") {
            val path = call.parameters.getAll("path").orEmpty().joinToString("/")
            // an airport from the database, else the build's file
            val stored = Airports.files[path]
            if (stored == null && path !in DATA_FILES) return@get call.respond(HttpStatusCode.NotFound)
            // the files change only with the build, an airport from the database with its content: a reload revalidates and gets 304 (the NLU weights are 1.4 MB)
            val tag = "\"${atc.protocol.BUILD_ID}${stored?.let { "-" + it.hashCode().toUInt().toString(16) }.orEmpty()}\""
            call.response.header(HttpHeaders.CacheControl, "no-cache")
            call.response.header(HttpHeaders.ETag, tag)
            if (call.request.headers[HttpHeaders.IfNoneMatch] == tag) return@get call.respond(HttpStatusCode.NotModified)
            val text = stored ?: resourceText(path) ?: return@get call.respond(HttpStatusCode.NotFound)
            call.respondText(text, ContentType.Application.Json)
        }
        get("/live") {
            val icao = call.request.queryParameters["ap"] ?: DEFAULT_AIRPORT
            if (!Airspace.known(icao)) return@get call.respond(HttpStatusCode.BadRequest)
            val src = live(icao)
            val wanted = call.request.queryParameters["cs"].orEmpty().split(',').map { it.trim() }.filter { CALLSIGN.matches(it) }.take(60)
            val dto = LiveDto(
                snapshot = src.snapshot(), metar = src.metar(), status = (src as? LiveFeed)?.status,
                endpoints = wanted.mapNotNull { cs -> src.routeEndpoints(cs)?.let { cs to it.toList() } }.toMap(),
                origins = wanted.mapNotNull { cs -> src.routeOrigin(cs)?.let { cs to it } }.toMap(),
            )
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondText(apiJson.encodeToString(LiveDto.serializer(), dto), ContentType.Application.Json)
        }
        // a pilot line spoken by voice v (pilotVoice(callsign).voiceSeed): synthesised once, then served from the cache
        get("/say") {
            val text = call.request.queryParameters["t"]?.take(300)?.takeIf { it.isNotBlank() } ?: return@get call.respond(HttpStatusCode.BadRequest)
            val voice = call.request.queryParameters["v"]?.toIntOrNull() ?: 0
            val sp = speech() ?: return@get call.respond(HttpStatusCode.ServiceUnavailable)
            val key = AudioStore.key(text, voice)
            val wav = AudioStore.get(key) ?: runCatching { sp.synth(text, voice) }.getOrNull()?.also { AudioStore.put(key, it) }
                ?: return@get call.respond(HttpStatusCode.ServiceUnavailable)
            call.response.header(HttpHeaders.CacheControl, "public, max-age=86400, immutable")
            call.respondBytes(wav, ContentType("audio", "wav"))
        }
        historyRoutes(history, build, userId = { call -> auth?.userId(call) ?: 0 })
        authRoutes(auth, history)
        get("/favicon.ico") { call.respondBytes(FAVICON_SVG.encodeToByteArray(), ContentType.Image.SVG) }
        // the Compose for Web bundle, built by :web
        staticResources("/", "static") {
            preCompressed(CompressedFileType.GZIP)
            // webpack names the wasm by content hash: cache it forever; index.html and atc.js must always revalidate
            cacheControl { url ->
                val name = url.path.substringAfterLast("/").removeSuffix(".gz").removeSuffix(".br")
                if (HASHED.matches(name)) listOf(CacheControl.MaxAge(365 * 24 * 3600, visibility = CacheControl.Visibility.Public))
                else listOf(CacheControl.NoCache(null))
            }
        }
    }
}

fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    DefaultHistory.start()
    embeddedServer(Netty, port = port) {
        module()
    }.start(wait = true)
}

/** The airports read from the database at startup; until then, and without a database, the build's own files serve. */
object Airports {
    /** Data file path → text; empty = nothing loaded. */
    @Volatile var files: Map<String, String> = emptyMap()
        private set

    fun loadFrom(db: ClickHouseHistory) {
        runCatching { db.airports().also { check(it.any { a -> a.icao == DEFAULT_AIRPORT }) { "no $DEFAULT_AIRPORT" } } }
            .onSuccess { use(it) }
            .onFailure { System.err.println("airports not read from the database, using the bundled files: ${it.message}") }
    }

    fun use(airports: List<AirportData>) {
        files = AirportData.files(airports)
        AirportSource.text = { files[it] ?: resourceText(it) }
        println("airports from the database: ${airports.joinToString { it.icao }}")
    }
}

/** History from the environment: migrated at startup, and offered (else 503) only once the schema is in place. */
object DefaultHistory {
    @Volatile var store: HistoryStore? = null
        private set

    fun start() {
        val s = HistoryStore.fromEnv() ?: return
        Thread {
            runCatching { s.migrate() }
                .onSuccess { store = s; Airports.loadFrom(s) }
                .onFailure { System.err.println("history migrations failed, history off: ${it.message}") }
        }.start()
    }
}
