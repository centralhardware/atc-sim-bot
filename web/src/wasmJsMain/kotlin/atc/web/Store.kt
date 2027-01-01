@file:OptIn(ExperimentalWasmJsInterop::class)

package atc.web

import androidx.compose.runtime.*
import atc.protocol.*
import io.ktor.client.*
import io.ktor.client.engine.js.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.js.ExperimentalWasmJsInterop

/** Client state, fed by the sim running in this page. */
/** Sessions per history page; matches the server's page size. */
private const val HISTORY_PAGE = 50

class Store(private val scope: CoroutineScope) {
    var static by mutableStateOf<StaticMsg?>(null)
    var state by mutableStateOf(StateMsg(running = false, speed = 1))
    /** The last session's summary, shown until the next start. */
    var summary by mutableStateOf<SummaryMsg?>(null)
    /** Show the airport ground view instead of the radar. */
    var groundView by mutableStateOf(false)
    /** The HELP page over the scope. */
    var showHelp by mutableStateOf(false)
    /** Personal best before the last summary arrived (so "new best" can be shown). */
    var previousBest by mutableStateOf<Int?>(null)
    val radio = mutableStateListOf<RadioMsg>()
    /** Every score change of the session, in order. */
    val scoreEvents = mutableStateListOf<ScoreEventDto>()
    /** The latest score change, shown as a toast and next to the plane for a few seconds (wall-clock ms it arrived). */
    var lastScore by mutableStateOf<Pair<ScoreEventDto, Double>?>(null)
    /** This browser's recorded sessions (null: not loaded, or history is off on the server). */
    var history by mutableStateOf<List<atc.SessionMetaDto>?>(null)
    /** A recorded session being played back (the scope shows it instead of the sim). */
    var viewer by mutableStateOf<Viewer?>(null)
    private var viewerJob: Job? = null

    /** True while older sessions may exist beyond the loaded pages. */
    var historyMore by mutableStateOf(false)
    /** False once the server said history is off (503) or could not be reached. */
    var historyAvailable by mutableStateOf(true)

    /** Telegram login: null when the server has it off (or is unreachable); [Login.user] null = not logged in. */
    var login by mutableStateOf<Login?>(null)

    fun loadLogin() = scope.launch {
        login = runCatching {
            val r = client.get("${pageOrigin()}/auth/me")
            if (r.status.value == 200) parseLogin(r.bodyAsText()) else null
        }.getOrNull()
    }

    /** Opens Telegram's login popup; on success this browser's sessions become the user's and the list reloads. */
    fun logIn() {
        val l = login ?: return
        telegramLogin(l.botId.toString(), "${pageOrigin()}/auth/telegram?sid=${browserSid()}") { body ->
            if (body.isNotEmpty()) runCatching { parseLogin(body) }.getOrNull()?.let { login = it; loadHistory() }
            else error = "Telegram login failed"
        }
    }

    fun logOut() = scope.launch {
        runCatching { client.post("${pageOrigin()}/auth/logout") }
        login = login?.copy(user = null)
        loadHistory()
    }

    /** Loads the newest page of history, or with [more] the next older page after the ones already shown. */
    fun loadHistory(more: Boolean = false) = scope.launch {
        val before = if (more) history?.lastOrNull()?.startedAt else null
        val page = runCatching {
            val r = client.get("${pageOrigin()}/sessions?sid=${browserSid()}" + (before?.let { "&before=$it" } ?: ""))
            if (r.status.value != 200) null
            else atc.HistoryJson.decodeFromString(kotlinx.serialization.builtins.ListSerializer(atc.SessionMetaDto.serializer()), r.bodyAsText())
        }.getOrNull()
        if (page == null) { if (!more) { history = null; historyAvailable = false }; return@launch }
        historyAvailable = true
        history = if (more) history.orEmpty() + page else page
        historyMore = page.size >= HISTORY_PAGE
    }

    fun openHistory(id: String) = scope.launch {
        busy = "Loading the recording…"
        val d = runCatching {
            atc.HistoryJson.decodeFromString(atc.SessionDetailDto.serializer(), client.get("${pageOrigin()}/sessions/$id?sid=${browserSid()}").bodyAsText()).also { local.loadAirport(it.meta.airport) }
        }.getOrNull()
        busy = null
        if (d == null) { error = "could not load that session"; return@launch }
        val v = Viewer(d)
        viewer = v; local.selectAirport(d.meta.airport); summary = null; selected = null; trails.clear(); lastTrailTime = -1.0
        seek(0.0)
        viewerJob?.cancel()
        viewerJob = scope.launch {
            while (isActive) {
                delay(250)
                if (v.playing) { seek((v.t + 0.25 * v.speed).coerceAtMost(v.end)); if (v.t >= v.end) v.playing = false }
            }
        }
    }

    /** Moves the playback to [t]: scope, radio and score log as they were then. */
    fun seek(t: Double) {
        val v = viewer ?: return
        v.t = t.coerceIn(0.0, v.end)
        receive(v.stateAt(v.t))
        radio.clear(); radio += v.radioAt(v.t)
        scoreEvents.clear(); scoreEvents += v.scoreAt(v.t)
    }

    /** CONTINUE FROM HERE: a live session from the viewer's position (null result: it started). */
    fun continueFromViewer() {
        val v = viewer ?: return
        val why = local.continueFrom(v.detail, v.t)
        if (why != null) { error = why; return }
        viewerJob?.cancel(); viewer = null
        static?.airport?.let { airport = it }
        trails.clear(); lastTrailTime = -1.0
    }

    fun closeViewer() {
        viewerJob?.cancel(); viewer = null
        radio.clear(); scoreEvents.clear(); trails.clear(); lastTrailTime = -1.0
        state = StateMsg(running = false, speed = 1)
        local.selectAirport(airport)
        loadHistory()
    }

    /** The side panel shows the score log instead of the radio. */
    var showScore by mutableStateOf(false)
    var selected by mutableStateOf<String?>(null)
    var connected by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    /** The server runs another build than this page: the page reloads once no session is open. */
    var newVersion by mutableStateOf(false)
    /** Only with no session open: a reload can't rebuild a session on new code (the browser keeps it otherwise). */
    private fun reloadIfQuiet(st: StateMsg?) { if (newVersion && (st == null || !st.running)) reloadPage() }
    /** A line about something under way ("Restoring session… 40%"), or null. */
    var busy by mutableStateOf<String?>(null)
    /** Last positions per callsign, oldest first, for history trails. */
    val trails = mutableStateMapOf<String, List<Pair<Double, Double>>>()

    private val client = HttpClient(Js)
    private var lastTrailTime = -1.0
    /** History uploads are failing; [unsavedUploads] wait in this browser and are retried. */
    var historyNotSaving by mutableStateOf(false)
    var unsavedUploads by mutableStateOf(0)
    private val local = LocalSim(scope, client, uploadStatus = { ok, queued -> historyNotSaving = !ok; unsavedUploads = queued }) { receive(it) }

    fun connect() {
        val l = local
        scope.launch {
            busy = "Loading…"
            try { l.init(airport) { busy = it }; connected = true } catch (e: CancellationException) { throw e } catch (e: Throwable) { error = "could not load the sim: ${e.message}" }
            busy = null
        }
        // a new build is announced by /version; the page reloads once no session is open
        scope.launch {
            while (isActive) {
                delay(60_000)
                val v = runCatching { client.get("${pageOrigin()}/version").bodyAsText().trim() }.getOrNull()
                if (v != null && v.isNotEmpty() && v != BUILD_ID && BUILD_ID != "dev") { newVersion = true; reloadIfQuiet(state) }
            }
        }
    }

    private fun receive(m: ServerMsg) {
        when (m) {
            is StaticMsg -> {
                static = m
                // a restored session may be at another airport than the last one chosen; a recording doesn't change the choice
                if (viewer == null && m.airport.isNotEmpty()) airport = m.airport
                if (m.build.isNotEmpty() && m.build != BUILD_ID && BUILD_ID != "dev") newVersion = true
            }
            is SummaryMsg -> {
                val key = bestKey(m.scenario)
                previousBest = bestScore(key)
                if (m.timed && (previousBest == null || m.score > previousBest!!)) saveBest(key, m.score)
                summary = m
            }
            is StateMsg -> {
                reloadIfQuiet(m)
                // the session just ended: silence the radio and clear the scope (the summary has the result)
                if (state.running && !m.running) { Voice.stopAll(); trails.clear() }
                if (m.time < lastTrailTime) trails.clear()
                if (m.time - lastTrailTime >= 4 * m.speed || m.time < lastTrailTime) {
                    lastTrailTime = m.time
                    for (p in m.planes) trails[p.cs] = ((trails[p.cs] ?: emptyList()) + (p.x to p.y)).takeLast(12)
                    val live = m.planes.map { it.cs }.toSet()
                    trails.keys.filter { it !in live }.forEach { trails.remove(it) }
                }
                state = if (m.running) m else m.copy(planes = emptyList())
                if (selected != null && m.planes.none { it.cs == selected }) selected = null
            }
            is RadioMsg -> {
                radio.add(m); if (radio.size > 400) radio.removeRange(0, radio.size - 400) }
            is ErrorMsg -> error = m.text
            is ScoreMsg -> {
                if (m.events.isNotEmpty() && m.events.first().t < (scoreEvents.lastOrNull()?.t ?: 0.0)) scoreEvents.clear()
                scoreEvents += m.events
                m.events.lastOrNull()?.let { lastScore = it to wallMs() }
            }
            else -> {}
        }
    }

    private fun send(m: ClientMsg) = local.send(m)

    /** The airport chosen for the next session; remembered in localStorage. */
    var airport by mutableStateOf(storedAirport().ifEmpty { atc.DEFAULT_AIRPORT }); private set
    /** The airport clicked and still on its way: the picker highlights it at once. */
    var pendingAirport by mutableStateOf<String?>(null); private set
    private var choosing: Job? = null
    /** Fetches the airport's data, then shows it; until then the last one stays chosen. */
    fun chooseAirport(icao: String) {
        if (icao == pendingAirport) return
        if (icao == airport) {
            // back to the one already shown: drop the one on its way
            if (pendingAirport != null) { choosing?.cancel(); choosing = null; pendingAirport = null; busy = null }
            return
        }
        choosing?.cancel()
        pendingAirport = icao
        // lazy: [choosing] is this job before any of it runs, even when the data is already here
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                busy = "Loading $icao…"
                local.loadAirport(icao)
                // a session or a recording opened meanwhile keeps its airport
                if (state.running || viewer != null) return@launch
                airport = icao; storeAirport(icao); summary = null; trails.clear(); local.selectAirport(icao)
            } catch (e: CancellationException) { throw e } catch (e: Throwable) { error = "could not load $icao: ${e.message}" } finally {
                if (choosing == coroutineContext[Job]) { busy = null; pendingAirport = null }
            }
        }
        choosing = job
        job.start()
    }
    /** Best scores are kept per airport; the default one keeps the keys it had before there was a choice. */
    fun bestKey(scenario: String) = (static?.airport ?: airport).let { if (it == atc.DEFAULT_AIRPORT) scenario else "$it-$scenario" }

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
    private var starting: Job? = null
    /** Starts a session; with another airport still on its way, at that one once it is shown (if it has the scenario). */
    fun start(scenario: String, seed: Long? = null) {
        starting?.cancel()
        val target = pendingAirport
        val loading = choosing
        if (target == null || loading == null) return startNow(scenario, seed)
        starting = scope.launch {
            loading.join()
            if (airport == target && static?.airport == target && static?.scenarios.orEmpty().any { it.id == scenario }) startNow(scenario, seed)
        }
    }
    private fun startNow(scenario: String, seed: Long?) { summary = null; scoreEvents.clear(); lastScore = null; radio.clear(); trails.clear(); lastTrailTime = -1.0; send(ControlMsg("start", value = if (departures) 1 else 0, scenario = scenario, seed = seed, timed = timed)) }
    fun stop() { Voice.stopAll(); send(ControlMsg("stop")) }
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

/** The login state from /auth/me: the bot for the button, and the logged-in user's name (null: nobody). */
data class Login(val bot: String, val botId: Long, val user: String?)

private fun parseLogin(text: String): Login {
    val o = kotlinx.serialization.json.Json.parseToJsonElement(text).jsonObject
    val u = o["user"] as? kotlinx.serialization.json.JsonObject
    val name = u?.let { it["username"]?.jsonPrimitive?.content?.takeIf { n -> n.isNotEmpty() }?.let { n -> "@$n" } ?: it["name"]?.jsonPrimitive?.content }
    return Login(o["bot"]!!.jsonPrimitive.content, o["botId"]!!.jsonPrimitive.content.toLong(), name)
}

/** Loads telegram.org's widget script, opens its login popup, POSTs the signed user to [url]; [done] gets the answer ('' on failure or cancel). */
private fun telegramLogin(botId: String, url: String, done: (String) -> Unit): Unit = js("""{
    var go = function () {
        window.Telegram.Login.auth({ bot_id: botId, request_access: 'write' }, function (user) {
            if (!user) { done(''); return; }
            fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(user), credentials: 'same-origin' })
                .then(function (r) { return r.ok ? r.text() : ''; }).then(function (t) { done(t); }, function () { done(''); });
        });
    };
    if (window.Telegram && window.Telegram.Login) { go(); return; }
    var s = document.createElement('script');
    s.src = 'https://telegram.org/js/telegram-widget.js?22';
    s.onload = go; s.onerror = function () { done(''); };
    document.head.appendChild(s);
}""")

fun bestScore(scenario: String): Int? = bestRaw(scenario).toIntOrNull()
private fun bestRaw(scenario: String): String = js("localStorage.getItem('atc-best-' + scenario) || ''")
private fun saveBest(scenario: String, score: Int): Unit = js("localStorage.setItem('atc-best-' + scenario, String(score))")
private fun storedAirport(): String = js("localStorage.getItem('atc-airport') || ''")
private fun storeAirport(icao: String): Unit = js("localStorage.setItem('atc-airport', icao)")
private fun storedTimed(): Boolean = js("localStorage.getItem('atc-timed') === 'timed'")
private fun storeTimed(on: Boolean): Unit = js("localStorage.setItem('atc-timed', on ? 'timed' : 'untimed')")
private fun storedWx(): Boolean = js("localStorage.getItem('atc-wx') !== 'off'")
private fun storeWx(on: Boolean): Unit = js("localStorage.setItem('atc-wx', on ? 'on' : 'off')")
private fun storedDepartures(): Boolean = js("localStorage.getItem('atc-position') === 'departure'")
private fun storeDepartures(on: Boolean): Unit = js("localStorage.setItem('atc-position', on ? 'departure' : 'approach')")

private fun reloadPage(): Unit = js("window.location.reload()")
fun wallMs(): Double = js("Date.now()")
private fun pageOrigin(): String = js("location.origin")
