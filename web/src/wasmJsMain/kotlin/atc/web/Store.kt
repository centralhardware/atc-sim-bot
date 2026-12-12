@file:OptIn(ExperimentalWasmJsInterop::class)

package atc.web

import androidx.compose.runtime.*
import atc.protocol.*
import io.ktor.client.*
import io.ktor.client.engine.js.*
import io.ktor.client.plugins.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlin.js.ExperimentalWasmJsInterop

private fun wsUrl(): String = js("(location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/ws'")
private fun reloadPage(): Unit = js("location.reload()")

/** Client state, fed by the /ws connection. */
class Store(private val scope: CoroutineScope) {
    var static by mutableStateOf<StaticMsg?>(null)
    var state by mutableStateOf(StateMsg(running = false, speed = 1))
    val radio = mutableStateListOf<RadioMsg>()
    var selected by mutableStateOf<String?>(null)
    var connected by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    /** Last positions per callsign, oldest first, for history trails. */
    val trails = mutableStateMapOf<String, List<Pair<Double, Double>>>()

    private var session: DefaultClientWebSocketSession? = null
    private val client = HttpClient(Js) { install(WebSockets) }
    private var lastTrailTime = -1.0

    fun connect() = scope.launch {
        var failures = 0
        while (isActive) {
            try {
                client.webSocket(wsUrl()) {
                    session = this; connected = true; failures = 0
                    radio.clear()
                    for (frame in incoming) if (frame is Frame.Text) receive(frame.readText())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                failures++
            }
            session = null; connected = false
            // repeated failures usually mean the session cookie is gone: the reload lands on /login
            if (failures >= 3) reloadPage()
            delay(2000)
        }
    }

    private fun receive(text: String) {
        when (val m = runCatching { ProtocolJson.decodeFromString(ServerMsg.serializer(), text) }.getOrNull()) {
            is StaticMsg -> static = m
            is StateMsg -> {
                if (m.time < lastTrailTime) trails.clear()
                if (m.time - lastTrailTime >= 4 * m.speed || m.time < lastTrailTime) {
                    lastTrailTime = m.time
                    for (p in m.planes) trails[p.cs] = ((trails[p.cs] ?: emptyList()) + (p.x to p.y)).takeLast(12)
                    val live = m.planes.map { it.cs }.toSet()
                    trails.keys.filter { it !in live }.forEach { trails.remove(it) }
                }
                state = m
                if (selected != null && m.planes.none { it.cs == selected }) selected = null
            }
            is RadioMsg -> { radio.add(m); if (radio.size > 400) radio.removeRange(0, radio.size - 400) }
            is ErrorMsg -> error = m.text
            null -> {}
        }
    }

    private fun send(m: ClientMsg) {
        val s = session ?: run { error = "not connected"; return }
        scope.launch { s.send(Frame.Text(ProtocolJson.encodeToString(ClientMsg.serializer(), m))) }
    }

    fun start() = send(ControlMsg("start"))
    fun stop() = send(ControlMsg("stop"))
    fun speed(v: Int) = send(ControlMsg("speed", v))
    fun command(text: String) {
        if (text.isBlank()) return
        error = null
        send(CommandMsg(text.trim(), selected))
    }
}
