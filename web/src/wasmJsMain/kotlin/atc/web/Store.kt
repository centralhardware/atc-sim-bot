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

/** This browser's session id, kept in localStorage so a reload finds the same sim. */
private fun sessionId(): String = js("""(function () {
  var k = 'atc-sid', v = null;
  try { v = localStorage.getItem(k); } catch (e) {}
  if (!v) { v = (crypto.randomUUID ? crypto.randomUUID() : String(Math.random()).slice(2) + Date.now()).replace(/[^A-Za-z0-9_-]/g, ''); try { localStorage.setItem(k, v); } catch (e) {} }
  return v;
})()""")
private fun wsBase(): String = js("(location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/ws?sid='")
private fun wsUrl(): String = wsBase() + sessionId()

/** Client state, fed by the /ws connection. */
class Store(private val scope: CoroutineScope) {
    var static by mutableStateOf<StaticMsg?>(null)
    var state by mutableStateOf(StateMsg(running = false, speed = 1))
    /** The last session's summary, shown until the next start. */
    var summary by mutableStateOf<SummaryMsg?>(null)
    /** Show the airport ground view instead of the radar. */
    var groundView by mutableStateOf(false)
    /** Personal best before the last summary arrived (so "new best" can be shown). */
    var previousBest by mutableStateOf<Int?>(null)
    val radio = mutableStateListOf<RadioMsg>()
    var selected by mutableStateOf<String?>(null)
    var connected by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    /** The server runs another build than this page: reload when it won't interrupt (paused, or no session). */
    var newVersion by mutableStateOf(false)
    private fun reloadIfQuiet(st: StateMsg?) { if (newVersion && (st == null || !st.running || st.paused)) reloadPage() }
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
                    send(ControlMsg("voice", if (Voice.enabled) 1 else 0))
                    for (frame in incoming) when (frame) {
                        is Frame.Text -> receive(frame.readText())
                        else -> {}
                    }
                    closeReason.await()?.message?.takeIf { it.isNotEmpty() }?.let { error = it }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                failures++
            }
            session = null; connected = false
            delay(if (failures > 3) 10_000 else 2000)
        }
    }

    private fun receive(text: String) {
        when (val m = runCatching { ProtocolJson.decodeFromString(ServerMsg.serializer(), text) }.getOrNull()) {
            is StaticMsg -> {
                static = m
                if (m.build.isNotEmpty() && m.build != BUILD_ID && BUILD_ID != "dev") newVersion = true
            }
            is SummaryMsg -> {
                previousBest = bestScore(m.scenario)
                if (m.timed && (previousBest == null || m.score > previousBest!!)) saveBest(m.scenario, m.score)
                summary = m
            }
            is StateMsg -> {
                reloadIfQuiet(m)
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
            is RadioMsg -> {
                radio.add(m); if (radio.size > 400) radio.removeRange(0, radio.size - 400) }
            is ErrorMsg -> error = m.text
            // pilot audio is fetched and decoded by the browser, off the render path
            is AudioMsg -> if (Voice.enabled) Voice.play(m.url)
            null -> {}
        }
    }

    private fun send(m: ClientMsg) {
        val s = session ?: run { error = "not connected"; return }
        scope.launch { s.send(Frame.Text(ProtocolJson.encodeToString(ClientMsg.serializer(), m))) }
    }

    /** The controller position: Departure when true, else Approach (the other side is AI); remembered in localStorage. */
    var departures by mutableStateOf(storedDepartures())
    fun toggleDepartures() = setPosition(!departures)
    fun setPosition(departure: Boolean) { departures = departure; storeDepartures(departure) }
    /** Timed score runs end at the scenario's limit and set a best; untimed (default) runs until stopped. */
    /** Weather radar layer on the scope; remembered in localStorage (default on). */
    var showWx by mutableStateOf(storedWx())
    fun toggleWx() { showWx = !showWx; storeWx(showWx) }
    var timed by mutableStateOf(storedTimed())
    fun setTimedRun(on: Boolean) { timed = on; storeTimed(on) }
    fun start(scenario: String, seed: Long? = null) { summary = null; send(ControlMsg("start", value = if (departures) 1 else 0, scenario = scenario, seed = seed, timed = timed)) }
    fun stop() = send(ControlMsg("stop"))
    fun togglePause() = send(if (state.paused) ResumeMsg else PauseMsg)
    fun setVoice(on: Boolean) { Voice.enabled = on; send(ControlMsg("voice", if (on) 1 else 0)) }
    fun pause() { if (!state.paused) send(PauseMsg) }
    fun speed(v: Int) = send(ControlMsg("speed", v))
    /** A quick instruction from the data block (level / heading / speed field). */
    fun commandFor(cs: String, text: String) { error = null; send(CommandMsg(text, cs)) }

    fun command(text: String) {
        if (text.isBlank()) return
        error = null
        send(CommandMsg(text.trim(), selected))
    }
}

fun bestScore(scenario: String): Int? = bestRaw(scenario).toIntOrNull()
private fun bestRaw(scenario: String): String = js("localStorage.getItem('atc-best-' + scenario) || ''")
private fun saveBest(scenario: String, score: Int): Unit = js("localStorage.setItem('atc-best-' + scenario, String(score))")
private fun storedTimed(): Boolean = js("localStorage.getItem('atc-timed') === 'timed'")
private fun storeTimed(on: Boolean): Unit = js("localStorage.setItem('atc-timed', on ? 'timed' : 'untimed')")
private fun storedWx(): Boolean = js("localStorage.getItem('atc-wx') !== 'off'")
private fun storeWx(on: Boolean): Unit = js("localStorage.setItem('atc-wx', on ? 'on' : 'off')")
private fun storedDepartures(): Boolean = js("localStorage.getItem('atc-position') === 'departure'")
private fun storeDepartures(on: Boolean): Unit = js("localStorage.setItem('atc-position', on ? 'departure' : 'approach')")

private fun reloadPage(): Unit = js("window.location.reload()")
