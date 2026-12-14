package atc

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.http.content.*
import io.ktor.server.http.content.*
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.autohead.*
import io.ktor.server.netty.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlin.time.Duration.Companion.seconds

private val HASHED = Regex("[0-9a-f]{16,}\\.(wasm|mjs|js)")

private const val FAVICON_SVG =
    "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 32 32'><rect width='32' height='32' rx='6' fill='#1c2631'/>" +
        "<circle cx='16' cy='16' r='11' fill='none' stroke='#55687c' stroke-width='1.5'/><circle cx='16' cy='16' r='5' fill='none' stroke='#55687c'/>" +
        "<rect x='19' y='8' width='4' height='4' fill='none' stroke='#e8f4ec' stroke-width='1.5'/></svg>"

/** A sid is client-generated; keep it short and plain so it cannot be abused as a key. */
private val SID = Regex("[A-Za-z0-9_-]{8,64}")

fun Application.module(sessions: Sessions) {
    install(AutoHeadResponse)
    install(WebSockets) { pingPeriod = 15.seconds }
    // on-the-fly compression for what has no precompressed copy (static files are served from .gz below)
    install(Compression) {
        gzip { minimumSize(1024) }
        deflate { minimumSize(1024) }
    }
    routing {
        get("/health") { call.respondText("ok") }
        // pilot audio by content key (see AudioStore): immutable, so the browser caches repeats
        get("/tts/{file}") {
            val key = call.parameters["file"]!!.removeSuffix(".wav")
            val b = AudioStore.get(key) ?: return@get call.respond(HttpStatusCode.NotFound)
            call.response.header(HttpHeaders.CacheControl, "public, max-age=86400, immutable")
            call.respondBytes(b, ContentType("audio", "wav"))
        }
        get("/favicon.ico") { call.respondBytes(FAVICON_SVG.encodeToByteArray(), ContentType.Image.SVG) }
        webSocket("/ws") {
            val sid = call.request.queryParameters["sid"]?.takeIf { SID.matches(it) }
                ?: return@webSocket close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "missing or bad sid"))
            val game = sessions.attach(sid)
                ?: return@webSocket close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "server full, try again later"))
            try {
                game.restoreIfSaved()
                val pump = launch { game.out.collect { send(Frame.Text(it)) } }
                for (m in game.hello()) send(Frame.Text(m))
                try {
                    for (frame in incoming) if (frame is Frame.Text) game.handle(frame.readText())
                } finally {
                    pump.cancel()
                }
            } finally {
                sessions.detach(sid)
            }
        }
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
    embeddedServer(Netty, port = port) {
        val sessions = Sessions(this, Airspace.load(), store = SessionStore.fromEnv())
        sessions.startReaper()
        module(sessions)
    }.start(wait = true)
}
