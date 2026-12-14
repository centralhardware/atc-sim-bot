package atc

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import atc.protocol.*
import kotlin.random.Random

/**
 * One browser's sim session on the server: [GameCore] on a coroutine tick loop. Everything leaves as JSON text frames
 * on [out]; see the protocol in README.
 */
class Game(
    private val air: Airspace,
    private val scope: CoroutineScope,
    private val tickMs: Long = 1000,
    private val speech: Speech? = null,
    private val rnd: () -> Random = { Random.Default },
    /** For tests: the live traffic source (default: the shared adsb.lol poller). */
    private val liveSource: LiveSource? = null,
    /** Saves the running session so a server restart can rebuild it; [sid] is the browser's session id. */
    private val store: SessionStore? = null,
    private val sid: String? = null,
    private val flushMs: Long = 5000,
    /** This server's build (tests override it). */
    private val buildId: String = BUILD_ID,
    configure: Sim.() -> Unit = {},
) {
    private val lock = Mutex()
    private val _out = MutableSharedFlow<String>(extraBufferCapacity = 1024)
    val out: SharedFlow<String> = _out
    @Volatile var voiceOn = false

    private fun encode(m: ServerMsg) = ProtocolJson.encodeToString(ServerMsg.serializer(), m)

    private val core = GameCore(air, out = { _out.tryEmit(encode(it)) }, parse = { parseLine(it, air) },
        live = { liveSource ?: LiveFeed.shared(air) }, buildId = buildId, configure = configure)

    val sim: Sim? get() = core.sim
    val speed get() = core.speed
    val paused get() = core.paused
    private var job: Job? = null

    fun staticMsg() = core.staticMsg()
    fun stateMsg() = core.stateMsg()

    init {
        core.onRadio = { m -> speak(m) }
        core.onEnd = {
            if (persist) { pending.clear(); persist = false; storeCall("end") { st, id -> st.end(id) } }
            job?.cancel(); job = null
        }
        core.record = { e -> record(e) }
        if (store != null && sid != null) scope.launch { while (isActive) { delay(flushMs); lock.withLock { flushLocked() } } }
    }

    private fun speak(m: RadioMsg) {
        if (!((m.from == "pilot" || m.from == "emergency") && voiceOn && speech != null)) return
        val voice = pilotVoice(m.callsign ?: m.text).voiceSeed
        // off the tick and the socket: the state keeps flowing; the client fetches the audio by URL when it's ready
        scope.launch(TtsDispatcher) {
            val key = AudioStore.key(m.text, voice)
            if (AudioStore.get(key) == null) {
                val wav = runCatching { speech.synth(m.text, voice) }.getOrNull() ?: return@launch
                AudioStore.put(key, wav)
            }
            _out.tryEmit(encode(AudioMsg(m.id, "/tts/$key.wav")))
        }
    }

    // ---- persistence: the start values and a log of ticks and commands; replaying the log rebuilds the session ----

    private var persist = false
    private var restoreTried = false
    private val pending = mutableListOf<LogEntry>()
    private var seq = 0
    /** Store calls, one at a time and in order, off the tick. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val storeIo = Dispatchers.IO.limitedParallelism(1)
    private fun storeCall(what: String, block: (SessionStore, String) -> Unit) {
        val st = store ?: return; val id = sid ?: return
        scope.launch(storeIo) { runCatching { block(st, id) }.onFailure { System.err.println("session store $what: ${it.message}") } }
    }
    private fun record(e: LogEntry) {
        if (!persist) return
        val last = pending.lastOrNull()
        if (e is LogEntry.Ticks && last is LogEntry.Ticks && last.dt == e.dt) pending[pending.lastIndex] = last.copy(n = last.n + e.n) else pending += e
    }
    /** Must hold the lock. */
    private fun flushLocked() {
        if (!persist || pending.isEmpty()) return
        val batch = pending.toList(); val first = seq
        seq += batch.size; pending.clear()
        storeCall("append") { st, id -> st.append(id, first, batch) }
    }

    /** Writes the pending log now (tests; normally every [flushMs]). */
    internal suspend fun flush() = lock.withLock { flushLocked() }
    /** One tick now, paused or not (tests). */
    internal suspend fun stepNow() = lock.withLock { core.step(1.0) }

    /**
     * After a restart: if this browser had a session running, rebuild it by replaying its log (no radio, audio or
     * state goes out meanwhile) and leave it paused.
     */
    suspend fun restoreIfSaved() {
        if (restoreTried) return
        restoreTried = true
        val st = store ?: return; val id = sid ?: return
        val saved = withContext(Dispatchers.IO) { runCatching { st.load(id) }.onFailure { System.err.println("session store load: ${it.message}") }.getOrNull() } ?: return
        lock.withLock {
            if (core.sim != null) return@withLock
            // recorded by another build: replaying it on this code would rebuild a different session (other spawns,
            // other STARs, commands landing on the wrong planes); say so and let the controller start afresh
            if (saved.spec.build != buildId) {
                storeCall("end") { s2, id2 -> s2.end(id2) }
                core.emit(null, "system", "The server was updated while your session was running; a session from an older version can't be " +
                    "restored exactly, so it was closed. Press Start for a new session.")
                return@withLock
            }
            core.replaying = true
            val s = try { begin(saved.spec, fresh = false) } finally { core.replaying = false }
            seq = saved.log.size
            core.replay(saved.log)
            if (core.running) {
                core.setPaused(true, announce = false)
                core.emit(null, "system", "Session restored after a server restart at T+%d:%02d. Paused: resume when ready.".fmt(s.simTime.toInt() / 60, s.simTime.toInt() % 60))
            }
            core.pushState()
        }
    }

    /** Sent to a client when it connects: geometry, state, and the recent radio log. */
    suspend fun hello(): List<String> = lock.withLock { core.hello().map(::encode) }

    // ---- protocol: client → server ----

    suspend fun handle(frame: String) {
        val msg = runCatching { ProtocolJson.decodeFromString(ClientMsg.serializer(), frame) }.getOrNull()
            ?: return lock.withLock { core.error("bad message") }
        when (msg) {
            is ControlMsg -> when (msg.action) {
                "start" -> start(msg.scenario, if (msg.value == 1) Position.DEPARTURE else Position.APPROACH, seed = msg.seed, timed = msg.timed)
                "stop" -> stop()
                "speed" -> setSpeed(msg.value ?: 1)
                "voice" -> voiceOn = (msg.value ?: 0) != 0
                "pause" -> setPaused(true)
                "resume" -> setPaused(false)
                else -> lock.withLock { core.error("unknown control ${msg.action}") }
            }
            is CommandMsg -> command(msg.callsign, msg.text)
            PauseMsg -> setPaused(true)
            ResumeMsg -> setPaused(false)
        }
    }

    /** Starts a session at [position]; the other position's traffic is flown by the AI controller. */
    suspend fun start(scenarioId: String? = null, position: Position = Position.APPROACH, seed: Long? = null, timed: Boolean = true) = lock.withLock {
        if (core.running) return@withLock
        begin(core.newSpec(scenarioId, position, seed, timed, rnd()), fresh = true)
        Unit
    }

    /** Must hold the lock. [fresh]: a new session (saved from the start); else one being restored. */
    private fun begin(spec: RunSpec, fresh: Boolean): Sim {
        job?.cancel()
        // live traffic can't be replayed: those sessions aren't saved
        persist = store != null && sid != null && spec.scenario?.let { Scenario.byId(it).source } != "live"
        pending.clear()
        if (fresh) { seq = 0; if (persist) storeCall("begin") { st, id -> st.begin(id, spec) } }
        val s = core.start(spec)
        job = scope.launch { loop(s) }
        return s
    }

    suspend fun stop() = lock.withLock { core.stop() }

    suspend fun setPaused(p: Boolean) = lock.withLock { core.setPaused(p) }

    suspend fun setSpeed(v: Int) = lock.withLock { core.setSpeed(v) }

    private suspend fun loop(s: Sim) {
        while (currentCoroutineContext().isActive) {
            delay(tickMs)
            lock.withLock {
                if (core.sim !== s || !core.running) return
                if (core.paused) return@withLock
                core.step(core.speed.toDouble())
            }
        }
    }

    /** A controller transmission. [callsign] may be null: then the text must start with one. */
    suspend fun command(callsign: String?, text: String) = lock.withLock { core.command(callsign, text) }
}
