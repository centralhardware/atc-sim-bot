package atc

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.http.content.*
import io.ktor.server.netty.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlin.time.Duration.Companion.seconds

/** A sid is client-generated; keep it short and plain so it cannot be abused as a key. */
private val SID = Regex("[A-Za-z0-9_-]{8,64}")

fun Application.module(sessions: Sessions) {
    install(WebSockets) { pingPeriod = 15.seconds }
    routing {
        get("/health") { call.respondText("ok") }
        webSocket("/ws") {
            val sid = call.request.queryParameters["sid"]?.takeIf { SID.matches(it) }
                ?: return@webSocket close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "missing or bad sid"))
            val game = sessions.attach(sid)
                ?: return@webSocket close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "server full, try again later"))
            try {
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
        staticResources("/", "static")
    }
}

fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    embeddedServer(Netty, port = port) {
        val sessions = Sessions(this, Airspace.load())
        sessions.startReaper()
        module(sessions)
    }.start(wait = true)
}
