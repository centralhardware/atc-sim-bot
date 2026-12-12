package atc

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.http.content.*
import io.ktor.server.netty.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import kotlin.time.Duration.Companion.seconds

@Serializable data class UserSession(val user: String)

/** Paths reachable without logging in. */
private val PUBLIC = setOf("/login", "/health")

private fun sha256(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())

fun Application.module(game: Game, password: String) {
    install(WebSockets) { pingPeriod = 15.seconds }
    install(Sessions) {
        cookie<UserSession>("atc_session") {
            cookie.path = "/"
            cookie.httpOnly = true
            cookie.maxAgeInSeconds = 30L * 24 * 3600
            cookie.extensions["SameSite"] = "Lax"
            // signing key derived from the password: changing the password logs everyone out
            transform(SessionTransportTransformerMessageAuthentication(sha256("atc-session:$password")))
        }
    }
    install(createApplicationPlugin("LoginGate") {
        onCall { call ->
            if (call.request.path() in PUBLIC || call.sessions.get<UserSession>() != null) return@onCall
            if (call.request.path() == "/ws") call.respond(HttpStatusCode.Unauthorized)
            else call.respondRedirect("/login")
        }
    })

    routing {
        get("/health") { call.respondText("ok") }
        get("/login") { call.respondText(LOGIN_PAGE, ContentType.Text.Html) }
        post("/login") {
            val given = call.receiveParameters()["password"].orEmpty()
            if (password.isNotEmpty() && MessageDigest.isEqual(sha256(given), sha256(password))) {
                call.sessions.set(UserSession("controller"))
                call.respondRedirect("/")
            } else call.respondText(LOGIN_PAGE.replace("<!--err-->", "<p class=err>Wrong password</p>"), ContentType.Text.Html, HttpStatusCode.Unauthorized)
        }
        get("/logout") { call.sessions.clear<UserSession>(); call.respondRedirect("/login") }
        webSocket("/ws") {
            val pump = launch { game.out.collect { send(Frame.Text(it)) } }
            for (m in game.hello()) send(Frame.Text(m))
            try {
                for (frame in incoming) if (frame is Frame.Text) game.handle(frame.readText())
            } finally {
                pump.cancel()
            }
        }
        // the Compose for Web bundle, built by :web
        staticResources("/", "static")
    }
}

private val LOGIN_PAGE = """
<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>KUL Approach — login</title>
<style>
 body{margin:0;height:100vh;display:flex;align-items:center;justify-content:center;background:#05100b;color:#7dffb0;font:15px ui-monospace,Menlo,monospace}
 form{display:flex;flex-direction:column;gap:12px;padding:28px;border:1px solid #1d4a32;border-radius:8px;background:#081a12}
 input,button{font:inherit;padding:8px 10px;border-radius:4px;border:1px solid #1d4a32;background:#03140c;color:#7dffb0}
 button{cursor:pointer;background:#0e3a24}.err{color:#ff6b6b;margin:0}
</style></head><body>
<form method="post" action="/login"><b>KUL APPROACH</b><input type="password" name="password" placeholder="Password" autofocus><!--err--><button>Sign in</button></form>
</body></html>
""".trimIndent()

fun main() {
    val password = System.getenv("ATC_PASSWORD").orEmpty()
    if (password.isEmpty()) System.err.println("ATC_PASSWORD is not set: nobody can log in")
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    embeddedServer(Netty, port = port) {
        val game = Game(Airspace.load(), this)
        module(game, password)
    }.start(wait = true)
}
