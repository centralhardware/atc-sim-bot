@file:OptIn(ExperimentalWasmJsInterop::class)

package atc.web

import atc.*
import atc.protocol.*
import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.random.Random

private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

private fun origin(): String = js("location.origin")
private fun encodeUri(s: String): String = js("encodeURIComponent(s)")
private fun loadSaved(): String? = js("localStorage.getItem('atc-run')")
private fun storeSaved(v: String): Unit = js("{ try { localStorage.setItem('atc-run', v); } catch (e) { console.log('[atc] save failed', e); } }")
private fun clearSaved(): Unit = js("localStorage.removeItem('atc-run')")
/** Saves when the page goes away or is hidden (mobile Safari may skip pagehide). */
private fun onLeave(cb: () -> Unit): Unit = js("""{
    window.addEventListener('pagehide', function () { cb(); });
    document.addEventListener('visibilitychange', function () { if (document.visibilityState === 'hidden') cb(); });
}""")
private fun perfNow(): Double = js("performance.now()")
private fun newUuid(): String = js("(crypto.randomUUID ? crypto.randomUUID() : 'xxxxxxxx-xxxx-4xxx-8xxx-xxxxxxxxxxxx'.replace(/x/g, function () { return (Math.random() * 16 | 0).toString(16); }))")
/** This browser's id for the history (kept in localStorage; its sessions are listed for it only). */
fun browserSid(): String = js("""(function () {
  var k = 'atc-sid', v = null;
  try { v = localStorage.getItem(k); } catch (e) {}
  if (!v) { v = (crypto.randomUUID ? crypto.randomUUID() : String(Math.random()).slice(2) + Date.now()).replace(/[^A-Za-z0-9_-]/g, ''); try { localStorage.setItem(k, v); } catch (e) {} }
  return v;
})()""")
/**
 * The history upload queue, kept in localStorage ('atc-upq') so nothing is lost to a failed request, a deploy or a closed
 * tab: uploads go out one at a time in order (gzipped), and a failure leaves them queued for the next try. Answers the
 * server refuses for good (400/403/404/413) are dropped from the queue and reported. [status] gets (ok, still queued).
 */
private fun installUploadQueue(status: (Boolean, Int) -> Unit): Unit = js("""{
    var K = 'atc-upq', MAX = 4000000;
    var load = function () { try { return JSON.parse(localStorage.getItem(K) || '[]'); } catch (e) { return []; } };
    var store = function (q) {
        var t = JSON.stringify(q);
        while (t.length > MAX && q.length > 1) { q.splice(1, 1); t = JSON.stringify(q); }
        try { localStorage.setItem(K, t); } catch (e) { console.log('[atc] upload queue', e); }
    };
    var busy = false;
    var gz = function (body) {
        if (typeof CompressionStream === 'undefined') return Promise.resolve([new TextEncoder().encode(body), false]);
        return new Response(new Blob([body]).stream().pipeThrough(new CompressionStream('gzip'))).arrayBuffer().then(function (b) { return [b, true]; });
    };
    var flush = function (keepalive) {
        if (busy) return; var q = load();
        if (!q.length) { status(true, 0); return; }
        busy = true;
        var item = q[0];
        gz(item.body).then(function (p) {
            var h = { 'Content-Type': 'application/json' }; if (p[1]) h['X-Body-Encoding'] = 'gzip';
            return fetch(item.url, { method: 'POST', body: p[0], headers: h, credentials: 'same-origin', keepalive: !!keepalive && p[0].byteLength < 60000 });
        }).then(function (r) {
            var q2 = load();
            var gone = r.ok || r.status === 400 || r.status === 403 || r.status === 404 || r.status === 413;
            if (gone && q2.length && q2[0].id === item.id) { q2.shift(); store(q2); }
            busy = false;
            if (r.ok) { if (q2.length) flush(keepalive); else status(true, 0); }
            else { console.log('[atc] upload refused', r.status); status(false, q2.length); if (gone && q2.length) flush(keepalive); }
        }, function (e) { busy = false; console.log('[atc] upload', e); status(false, load().length); });
    };
    window.__atcUpload = function (url, body, keepalive) {
        var q = load(); q.push({ id: Date.now() + '-' + Math.random(), url: url, body: body }); store(q); flush(keepalive);
    };
    window.__atcFlush = function () { flush(false); };
    flush(false);
}""")
private fun queueUpload(url: String, body: String, keepalive: Boolean): Unit = js("window.__atcUpload(url, body, keepalive)")
private fun flushUploads(): Unit = js("window.__atcFlush && window.__atcFlush()")
private fun consoleLog(s: String): Unit = js("console.log(s)")

/** The open session as kept in localStorage: replaying [log] from [spec] on the same build rebuilds it exactly. */
@Serializable
private data class SavedRun(
    val spec: RunSpec, val log: List<LogEntry>,
    /** The history recording: its id, start time, and how far it was uploaded. */
    val sessionId: String = "", val startedAt: Long = 0, val uploadedUntil: Double = -1.0,
)

private suspend fun fetchData(client: HttpClient, path: String) {
    DataFiles.texts[path] = client.get("${origin()}/data/$path").also { check(it.status == HttpStatusCode.OK) { "$path: ${it.status}" } }.bodyAsText()
}

/** Fetches the sim's data files (the list of airports, NLU model, scenarios) before the sim is touched; an airport's own come with [LocalSim.loadAirport]. */
suspend fun loadDataFiles(client: HttpClient) = coroutineScope {
    listOf("airports/index.json", "nlu/vocab.json", "nlu/weights.json", "scenarios/index.json").map { async { fetchData(client, it) } }.awaitAll()
    json.decodeFromString<List<String>>(DataFiles.texts.getValue("scenarios/index.json")).map { async { fetchData(client, "scenarios/$it.json") } }.awaitAll()
}

/**
 * The sim, run in this browser: [GameCore] on a one-second timer, its messages delivered straight to the UI. The
 * server is asked only for what it alone has: pilot voices and live feeds.
 * The open session is saved in localStorage (every few seconds and when the page goes away) and rebuilt on reload.
 */
class LocalSim(private val scope: CoroutineScope, private val client: HttpClient, private val uploadStatus: (Boolean, Int) -> Unit = { _, _ -> },
    private val deliver: (ServerMsg) -> Unit) {
    private lateinit var core: GameCore
    private val live = BrowserLive(scope, client)
    private var spec: RunSpec? = null
    private val log = mutableListOf<LogEntry>()
    private var loop: Job? = null
    /** Rebuilding a saved session: input waits. */
    var restoring = false; private set
    private var dirty = false
    private var recorder: Recorder? = null
    private val sid = browserSid()
    private val files = FileLoader(scope, { it in DataFiles.texts }) { fetchData(client, it) }

    /** Fetches [icao]'s data files, once: needed before the sim can be at that airport. An unknown airport is left alone. */
    suspend fun loadAirport(icao: String) {
        if (Airspace.known(icao)) files.load(listOf("airspace", "coastline", "ground").map { "airports/$icao/$it.json" })
    }

    /** Fetches the other airports ahead of a click, one at a time so that a chosen one still gets its share of the link. */
    private suspend fun prefetchAirports() {
        for (a in Airspace.airports) {
            try { loadAirport(a.icao) } catch (e: CancellationException) { throw e } catch (e: Throwable) { consoleLog("[atc] prefetch ${a.icao}: ${e.message}") }
        }
    }

    /** Sends what the recorder has (all of it, with the summary, when [final]). */
    private fun upload(final: Boolean = false, leaving: Boolean = false) {
        val r = recorder ?: return
        val up = r.take(log.toList(), force = final) ?: return
        queueUpload("${origin()}/sessions/${r.sessionId}?sid=$sid", HistoryJson.encodeToString(UploadDto.serializer(), up), leaving)
        dirty = true
    }
    private fun step(dt: Double) { core.step(dt); recorder?.afterStep() }

    /** Shows another airport (its data loaded: [loadAirport]) on the scope, for the next session (or the recording about to be played). */
    fun selectAirport(icao: String) { if (!restoring && ::core.isInitialized) core.selectAirport(icao) }

    suspend fun init(airport: String, onProgress: (String?) -> Unit) {
        installUploadQueue(uploadStatus)
        loadDataFiles(client)
        val at = airport.takeIf { Airspace.known(it) } ?: DEFAULT_AIRPORT
        loadAirport(at)
        core = GameCore(Airspace.load(at), out = deliver, parse = { parseLine(it) }, live = { live.also { it.start(core.air.def.icao) } })
        core.record = { e ->
            val last = log.lastOrNull()
            if (e is LogEntry.Ticks && last is LogEntry.Ticks && last.dt == e.dt) log[log.lastIndex] = last.copy(n = last.n + e.n) else log += e
            dirty = true
        }
        core.onEnd = {
            if (!core.replaying) { recorder?.afterStep(); upload(final = true) }
            recorder = null
            spec = null; log.clear(); clearSaved(); loop?.cancel(); loop = null
        }
        core.onRadio = { m ->
            // tower in one voice of its own, every pilot in the voice its callsign picks
            if ((m.from == "pilot" || m.from == "emergency" || m.from == "tower") && Voice.enabled)
                Voice.play("${origin()}/say?v=${pilotVoice(if (m.from == "tower") "TOWER" else m.cs ?: m.text).voiceSeed}&t=${encodeUri(m.text.removePrefix("Tower: "))}")
        }
        core.hello().forEach(deliver)
        consoleLog("[atc] sim ready")
        restore(onProgress)
        scope.launch { prefetchAirports() }
        onLeave { upload(leaving = true); save() }
        scope.launch { while (isActive) { delay(5000); if (dirty) save() } }
        scope.launch { while (isActive) { delay(30_000); if (core.running) upload() else flushUploads() } }
    }

    private fun save() {
        val sp = spec ?: return
        dirty = false
        val r = recorder
        storeSaved(json.encodeToString(SavedRun.serializer(), SavedRun(sp, log.toList(), r?.sessionId.orEmpty(), r?.startedAt ?: 0, r?.uploadedUntil ?: -1.0)))
    }

    private suspend fun restore(onProgress: (String?) -> Unit) {
        val saved = loadSaved()?.let { runCatching { json.decodeFromString(SavedRun.serializer(), it) }.getOrNull() } ?: return
        // only a change in the sim's behaviour closes a saved session; a UI or server deploy doesn't
        if (saved.spec.sim != SIM_VERSION) {
            clearSaved()
            core.emit(null, "system", "The game was updated since your last session; a session from an older version can't be rebuilt " +
                "exactly, so it was closed. Press Start for a new session.")
            return
        }
        restoring = true
        val t0 = perfNow()
        try {
            loadAirport(saved.spec.airport)
            core.replaying = true
            core.start(saved.spec)
            // the recording goes on: what was uploaded already is not recorded again
            recorder = saved.sessionId.takeIf { it.isNotEmpty() }?.let { Recorder(core, it, saved.startedAt, saved.uploadedUntil) }
            val total = saved.log.sumOf { if (it is LogEntry.Ticks) it.n else 1 }.coerceAtLeast(1)
            var done = 0
            for (e in saved.log) {
                when (e) {
                    is LogEntry.Ticks -> repeat(e.n) {
                        step(e.dt)
                        // let the page paint now and then
                        if (++done % 200 == 0) { onProgress("Restoring session… ${done * 100 / total}%"); yield() }
                    }
                    is LogEntry.Command -> { core.command(e.callsign, e.text, e.nlu); done++ }
                }
                if (!core.running) break
            }
        } finally { core.replaying = false; restoring = false; onProgress(null) }
        if (!core.running) { clearSaved(); core.pushState(); return }
        spec = saved.spec; log.clear(); log += saved.log
        deliver(core.staticMsg()) // its airport and runway direction
        // the rebuilt radio log, as it was
        core.radio.forEach(deliver)
        deliver(core.scoreHistory())
        core.setPaused(true, announce = false)
        val s = core.sim!!
        consoleLog("[atc] restored T+${s.simTime.toInt()}s in ${(perfNow() - t0).toInt()} ms")
        core.emit(null, "system", "Session restored at T+%d:%02d (%.1f s). Paused: resume when ready.".fmt(s.simTime.toInt() / 60, s.simTime.toInt() % 60, (perfNow() - t0) / 1000))
        core.pushState()
        startLoop()
    }

    private fun startLoop() {
        loop?.cancel()
        loop = scope.launch {
            while (isActive) {
                delay(1000)
                if (!core.running) break
                if (!core.paused) step(core.speed.toDouble())
            }
        }
    }

    fun send(m: ClientMsg) {
        if (restoring) return
        when (m) {
            is ControlMsg -> when (m.action) {
                "start" -> start(m.scenario, if (m.value == 1) Position.DEPARTURE else Position.APPROACH, m.seed, m.timed)
                "stop" -> core.stop()
                "speed" -> core.setSpeed(m.value ?: 1)
                "voice" -> {}
                "pause" -> core.setPaused(true)
                "resume" -> core.setPaused(false)
                else -> core.error("unknown control ${m.action}")
            }
            is CommandMsg -> command(m.callsign, m.text)
            PauseMsg -> core.setPaused(true)
            ResumeMsg -> core.setPaused(false)
        }
    }

    private fun start(scenario: String?, position: Position, seed: Long?, timed: Boolean) {
        if (core.running) return
        val sp = core.newSpec(scenario, position, seed, timed, Random.Default)
        log.clear()
        // live traffic can't be replayed: those sessions aren't saved
        spec = sp.takeIf { Scenario.byId(sp.scenario).source != "live" }
        core.start(sp)
        recorder = Recorder(core, newUuid(), nowMs()).also { it.afterStep() }
        save()
        startLoop()
    }

    /**
     * CONTINUE FROM HERE: rebuilds the recorded run [d] up to [at] and goes on live from there, as a new history entry
     * (its parent and fork time recorded). Null when it worked, else why not (the sim is left as it was: no session).
     */
    fun continueFrom(d: SessionDetailDto, at: Double): String? {
        if (core.running) return "a session is open"
        return when (val r = rebuildTo(core, d, at)) {
            is ForkResult.Refused -> { if (core.running) { core.replaying = true; core.stop(); core.replaying = false }; r.reason }
            is ForkResult.Rebuilt -> {
                val sp = r.spec.copy(build = BUILD_ID)
                log.clear(); log += r.log
                spec = sp.takeIf { Scenario.byId(sp.scenario).source != "live" }
                recorder = Recorder(core, newUuid(), nowMs(), uploadedUntil = r.t - 1e-6,
                    parentSessionId = d.meta.sessionId, forkTMs = kotlin.math.round(r.t * 1000).toLong())
                deliver(core.staticMsg())
                core.radio.forEach(deliver)
                deliver(core.scoreHistory())
                core.setPaused(true, announce = false)
                core.emit(null, "system", "Continuing ${d.meta.scenario} from T+%d:%02d with the score at %d. Paused: resume when ready."
                    .fmt(r.t.toInt() / 60, r.t.toInt() % 60, core.sim!!.score))
                core.pushState()
                recorder?.afterStep()
                save()
                startLoop()
                null
            }
        }
    }

    private fun command(callsign: String?, text: String) {
        // a line the parsers can't read goes to the NLU model; its answer is logged with the command, so a replay
        // reads the line the same way after the model is retrained
        val line = core.lineOf(callsign, text)
        val nlu = if (line != null && line.isNotBlank() && parseLine(line) == null)
            (runCatching { Nlu.Shared.get(core.air.def).parse(line) }.getOrNull() as? NluResult.Commands)?.cmds
        else null
        core.command(callsign, text, nlu)
    }
}

/** The live feed through the server's /live: polled while a live session runs. */
private class BrowserLive(private val scope: CoroutineScope, private val client: HttpClient) : LiveSource {
    private var last: LiveDto? = null
    private var fetchedAt = 0L
    private var job: Job? = null
    private val endpoints = mutableMapOf<String, Set<String>>()
    private val origins = mutableMapOf<String, String>()

    private var airport = ""

    fun start(icao: String) {
        if (job != null && icao == airport) return
        // another airport: its own feed, from scratch
        job?.cancel(); airport = icao; last = null; fetchedAt = 0L
        job = scope.launch {
            while (isActive) {
                val want = last?.snapshot?.aircraft.orEmpty().map { it.callsign.trim() }.filter { it.isNotEmpty() && it !in endpoints }.take(60)
                runCatching { json.decodeFromString(LiveDto.serializer(), client.get("${origin()}/live?ap=$icao&cs=${want.joinToString(",")}").bodyAsText()) }
                    .onSuccess { d -> last = d; fetchedAt = nowMs(); d.endpoints.forEach { (k, v) -> endpoints[k] = v.toSet() }; origins += d.origins }
                delay(if (last?.snapshot == null) 3000 else 12_000)
            }
        }
    }

    // a snapshot older than a minute means the feed is down
    override fun snapshot(): LiveSnapshot? = last?.snapshot?.takeIf { nowMs() - fetchedAt < 60_000 }
    override fun metar(): Metar? = last?.metar
    override fun routeEndpoints(callsign: String): Set<String>? = endpoints[callsign]
    override fun routeOrigin(callsign: String): String? = origins[callsign]
}
