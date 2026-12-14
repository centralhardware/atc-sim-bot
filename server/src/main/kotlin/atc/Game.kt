package atc

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import atc.protocol.*
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * The one sim session of this server. Owns the tick loop and turns sim events into radio transmissions.
 * Everything leaves as JSON text frames on [out]; see the protocol in README.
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
    private val configure: Sim.() -> Unit = {},
) {
    private val lock = Mutex()
    private val _out = MutableSharedFlow<String>(extraBufferCapacity = 1024)
    val out: SharedFlow<String> = _out
    @Volatile var voiceOn = false
    private var nextId = 1

    var sim: Sim? = null; private set
    var speed = 1; private set
    private var job: Job? = null
    private val radio = ArrayDeque<RadioMsg>()

    // ---- protocol: server → client ----

    private val coastline by lazy { Airspace.coastline() }

    private fun encode(m: ServerMsg) = ProtocolJson.encodeToString(ServerMsg.serializer(), m)

    fun staticMsg() = StaticMsg(
        sectorNm = SECTOR_NM, build = BUILD_ID,
        runways = air.runways.map { RunwayDto(it.id, it.thr.x, it.thr.y, it.course, it.active) },
        fixes = air.fixes.map { FixDto(it.name, it.pos.x, it.pos.y, it.entry) },
        stars = air.stars.map { s -> StarDto(s.name, s.runway, s.legs.map { it.fix.name }) },
        coastline = coastline,
        ground = Ground.shared(air)?.let { g ->
            fun r(v: Double) = Math.round(v * 10000) / 10000.0
            GroundMapDto(
                taxiways = g.def.edges.map { e -> val a = g.pos.getValue(e[0]); val b = g.pos.getValue(e[1]); listOf(r(a.x), r(a.y), r(b.x), r(b.y)) },
                runways = g.def.runways.map { rw -> rw.line.map { air.toVec(it[0], it[1]).let { v -> listOf(r(v.x), r(v.y)) } } },
                stands = g.stands.map { StandDto(it.ref, r(it.pos.x), r(it.pos.y)) },
                aprons = g.def.aprons.map { a -> a.map { air.toVec(it[0], it[1]).let { v -> listOf(r(v.x), r(v.y)) } } },
                terminals = g.def.terminals.map { t -> t.outline.map { air.toVec(it[0], it[1]).let { v -> listOf(r(v.x), r(v.y)) } } },
            )
        },
        credits = listOf("Ground layout: OpenStreetMap contributors (ODbL)", "ADS-B data: adsb.lol (ODbL)", "Weather: aviationweather.gov", "Coastline: Natural Earth", "Navdata: CAAM eAIP"),
        scenarios = Scenario.all.map { ScenarioDto(it.id, it.name, it.description, it.timeLimitMin, it.timetable.isNotEmpty()) },
        approaches = air.approaches.map { a ->
            val legs = (a.transitions.values.flatten() + a.final).distinctBy { it.fix.name }
            ApproachDto(
                a.name, a.runway,
                paths = a.transitions.values.map { t -> (t + a.final).map { it.fix.name } },
                alts = legs.mapNotNull { l -> l.altFt?.let { l.fix.name to it } }.toMap(),
                missedFix = a.missedFix.name, missedAlt = a.missedAltFt, holdInbound = a.holdInbound,
            )
        },
    )

    fun stateMsg(): StateMsg {
        val s = sim ?: return StateMsg(running = false, speed = speed, paused = paused)
        return StateMsg(
            running = job?.isActive == true, speed = speed, paused = paused,
            ground = s.planes.mapNotNull { p -> p.ground?.takeIf { it.stage != GroundStage.GONE }?.let { m ->
                GroundAcDto(p.callsign, p.type.code, p.pos.x, p.pos.y, p.hdg, m.stage.name, m.stand.ref) } },
            live = if (s.isLive) "LIVE %s · %s".format(java.time.LocalTime.now(java.time.ZoneOffset.UTC).withNano(0).toString().take(5) + "Z", s.liveStatus ?: "connecting") else null,
            scenario = s.scenario.id, timeLeftS = s.scenario.timeLimitMin?.takeIf { s.timed }?.let { (it * 60 - s.simTime).coerceAtLeast(0.0) },
            time = s.simTime, score = s.score, landed = s.landed, info = s.atis, windGust = s.windGustKt?.roundToInt(), visibility = s.fieldVisibilityM(), ceiling = s.fieldCeilingFt(),
            windFrom = s.windFrom.roundToInt(), windKt = s.windKt.roundToInt(), qnh = s.qnh,
            gameOver = s.gameOver,
            conflicts = s.conflicts.map { listOf(it.first, it.second) },
            runwayBusy = s.runwayBusyUntil.filter { it.value > s.simTime }.mapValues { it.value - s.simTime },
            notes = s.log.toList(),
            weather = WxLevel.entries.flatMap { lv -> s.weather.mapNotNull { c -> c.contour(lv)?.let { pts -> WxContourDto(lv.ordinal + 1, pts.map { listOf(it.x, it.y) }) } } },
            planes = s.active().map { p ->
                PlaneDto(
                    cs = p.callsign, spoken = Phrase.callsign(p), type = p.type.code, heavy = p.type.heavy,
                    x = p.pos.x, y = p.pos.y, alt = p.alt, hdg = p.hdg, ias = p.ias, gs = p.vel.len() * 3600, vs = p.vs,
                    phase = p.phase.name, label = s.stateLabel(p),
                    cmdHdg = p.cmdHdg, cmdAlt = p.cmdAlt, cmdIas = p.cmdIas,
                    star = if (p.departure) p.sid?.name ?: "" else p.fsm.star.name, origin = route(p), rwy = p.fsm.rwy?.id ?: p.expectedRunway, approach = p.approachName, departure = p.departure, ai = p.ai, emergency = p.emergency?.label,
                )
            },
        )
    }

    /** "SIN→KUL" for an arrival, "KUL→SIN" for a departure; empty when unknown. */
    private fun route(p: Plane): String = when {
        p.departure -> p.dest.takeIf { it.isNotEmpty() }?.let { "KUL→${air.iata(it)}" }
        else -> p.origin.takeIf { it.isNotEmpty() }?.let { "${air.iata(it)}→KUL" }
    }.orEmpty()

    private fun pushState() { if (!replaying) _out.tryEmit(encode(stateMsg())) }

    // ---- persistence: the start values and a log of ticks and commands; replaying the log rebuilds the session ----

    private var persist = false
    private var replaying = false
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
        if (replaying || !persist) return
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
    init {
        if (store != null && sid != null) scope.launch { while (isActive) { delay(flushMs); lock.withLock { flushLocked() } } }
    }

    /** Writes the pending log now (tests; normally every [flushMs]). */
    internal suspend fun flush() = lock.withLock { flushLocked() }
    /** One tick now, paused or not (tests). */
    internal suspend fun stepNow() = lock.withLock { sim?.let { stepLocked(it, 1.0) } }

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
            if (sim != null) return@withLock
            // recorded by another build: replaying it on this code would rebuild a different session (other spawns,
            // other STARs, commands landing on the wrong planes); say so and let the controller start afresh
            if (saved.spec.build != buildId) {
                storeCall("end") { s2, id2 -> s2.end(id2) }
                emit(null, "system", "The server was updated while your session was running; a session from an older version can't be " +
                    "restored exactly, so it was closed. Press Start for a new session.")
                return@withLock
            }
            val s = startLocked(saved.spec, fresh = false)
            seq = saved.log.size
            replaying = true
            try {
                for (e in saved.log) when (e) {
                    is LogEntry.Ticks -> repeat(e.n) { if (sim === s && job != null) stepLocked(s, e.dt) }
                    is LogEntry.Command -> if (sim === s && job != null) commandLocked(e.callsign, e.text)
                }
            } finally { replaying = false }
            if (job != null) {
                paused = true
                emit(null, "system", "Session restored after a server restart at T+%d:%02d. Paused: resume when ready.".format(s.simTime.toInt() / 60, s.simTime.toInt() % 60))
            }
            pushState()
        }
    }

    private fun emit(cs: String?, from: String, text: String) {
        val m = RadioMsg(sim?.simTime ?: 0.0, from, text, cs, id = nextId++)
        radio.addLast(m); while (radio.size > 500) radio.removeFirst()
        if (replaying) return
        _out.tryEmit(encode(m))
        if ((from == "pilot" || from == "emergency") && voiceOn && speech != null) {
            val voice = atc.protocol.pilotVoice(cs ?: text).voiceSeed
            // off the tick and the socket: the state keeps flowing; the client fetches the audio by URL when it's ready
            scope.launch(TtsDispatcher) {
                val key = AudioStore.key(text, voice)
                if (AudioStore.get(key) == null) {
                    val wav = runCatching { speech.synth(text, voice) }.getOrNull() ?: return@launch
                    AudioStore.put(key, wav)
                }
                _out.tryEmit(encode(AudioMsg(m.id, "/tts/$key.wav")))
            }
        }
    }

    /** Sent to a client when it connects: geometry, state, and the recent radio log. */
    suspend fun hello(): List<String> = lock.withLock { listOf(encode(staticMsg()), encode(stateMsg())) + radio.map(::encode) }

    // ---- protocol: client → server ----

    suspend fun handle(frame: String) {
        val msg = runCatching { ProtocolJson.decodeFromString(ClientMsg.serializer(), frame) }.getOrNull()
            ?: return error("bad message")
        when (msg) {
            is ControlMsg -> when (msg.action) {
                "start" -> start(msg.scenario, if (msg.value == 1) Position.DEPARTURE else Position.APPROACH, seed = msg.seed, timed = msg.timed)
                "stop" -> stop()
                "speed" -> setSpeed(msg.value ?: 1)
                "voice" -> voiceOn = (msg.value ?: 0) != 0
                "pause" -> setPaused(true)
                "resume" -> setPaused(false)
                else -> error("unknown control ${msg.action}")
            }
            is CommandMsg -> command(msg.callsign, msg.text)
            PauseMsg -> setPaused(true)
            ResumeMsg -> setPaused(false)
        }
    }

    private fun error(text: String) { if (!replaying) _out.tryEmit(encode(ErrorMsg(text))) }

    /** Starts a session at [position]; the other position's traffic is flown by the AI controller. */
    suspend fun start(scenarioId: String? = null, position: Position = Position.APPROACH, seed: Long? = null, timed: Boolean = true) = lock.withLock {
        if (job?.isActive == true) return@withLock
        startLocked(RunSpec(scenarioId, position == Position.DEPARTURE, seed, rnd().nextLong(), timed, buildId), fresh = true)
        Unit
    }

    /** Must hold the lock. [fresh]: a new session (saved from the start); else one being restored. */
    private fun startLocked(spec: RunSpec, fresh: Boolean): Sim {
        val sc = if (spec.scenario == null) Scenario.CLASSIC else Scenario.byId(spec.scenario)
        val position = if (spec.departure) Position.DEPARTURE else Position.APPROACH
        val r = Random(spec.rngSeed)
        val s = Sim(air, r, sc, departures = true, seed = spec.seed ?: (r.nextLong(1, 1_000_000_000L)),
            live = if (sc.source == "live") liveSource ?: LiveFeed.shared(air) else null, position = position, aiOthers = true, timed = spec.timed).apply { variedReadbacks = true }.apply(configure)
        sim = s
        // live traffic can't be replayed: those sessions aren't saved
        persist = store != null && sid != null && sc.source != "live"
        pending.clear()
        if (fresh) { seq = 0; if (persist) storeCall("begin") { st, id -> st.begin(id, spec) } }
        radio.clear()
        s.atisIdx = s.rnd.nextInt(4)
        emit(null, "system", if (position == Position.DEPARTURE) "Kuala Lumpur Departure open. Departures off 32L and 32R on their SIDs; arrivals are worked by Approach (dimmed)."
            else "Kuala Lumpur Approach open. Runways 32L and 32R, information ${s.atis}. Departures are worked by Departure (dimmed).")
        job = scope.launch { loop(s) }
        pushState()
        return s
    }

    suspend fun stop() = lock.withLock { end(null) }

    /** Must hold the lock. */
    private fun end(reason: String?, failed: Boolean = true) {
        val s = sim ?: return
        if (job == null) return
        emit(null, "system", (reason?.let { if (failed) "$it. GAME OVER. " else "$it. " } ?: "") + "Approach closed. Final score ${s.score}, ${s.landed} landed.")
        _out.tryEmit(encode(summary(s, reason ?: "Closed by the controller")))
        if (persist) { pending.clear(); persist = false; storeCall("end") { st, id -> st.end(id) } }
        val j = job
        job = null
        pushState()
        j?.cancel()
    }

    /** Paused: the loop keeps running but the sim does not tick; commands still apply (clearances, movement frozen). */
    var paused = false
        private set

    suspend fun setPaused(p: Boolean) = lock.withLock {
        if (paused == p) return@withLock
        paused = p
        if (sim != null && job != null) emit(null, "system", if (p) "Simulation paused." else "Simulation resumed.")
        pushState()
    }

    suspend fun setSpeed(v: Int) = lock.withLock {
        if (v !in setOf(1, 2, 4)) return@withLock error("speed must be 1, 2 or 4")
        speed = v
        pushState()
    }

    private suspend fun loop(s: Sim) {
        while (currentCoroutineContext().isActive) {
            delay(tickMs)
            lock.withLock {
                if (sim !== s || job == null) return
                if (paused) return@withLock
                stepLocked(s, speed.toDouble())
            }
        }
    }

    /** One tick: must hold the lock. */
    private fun stepLocked(s: Sim, dt: Double) {
        record(LogEntry.Ticks(dt, 1))
        for (e in s.tick(dt)) onEvent(s, e)
        pushState()
        s.metarNote?.let { emit(null, "system", it); s.metarNote = null }
        s.systemNotes.forEach { emit(null, "system", it) }; s.systemNotes.clear()
        s.gameOver?.let { end(it) }
        s.finished?.let { end(it, failed = false) }
    }

    /** A controller transmission. [callsign] may be null: then the text must start with one. */
    suspend fun command(callsign: String?, text: String) = lock.withLock { commandLocked(callsign, text) }

    private fun commandLocked(callsign: String?, text: String) {
        val s = sim ?: return error("no session, press Start")
        record(LogEntry.Command(callsign, text))
        val split = splitCallsign(text, air)
        val cs = callsign ?: split?.first ?: text.substringBefore(' ')
        val p = s.find(cs) ?: return error("unknown callsign $cs")
        if (p.ai) return error("${p.callsign} is not on your frequency (${if (p.departure) "Departure" else "Approach"}; switch position before starting)")
        val line = when {
            callsign == null && split != null -> split.second
            callsign == null -> text.substringAfter(' ', "")
            split != null && split.first.equals(p.callsign, true) -> split.second
            else -> text
        }
        emit(p.callsign, "atc", "${Phrase.callsign(p)}, ${line.trim()}")
        val cmds = parseLine(line, air)
        if (cmds == null) { emit(p.callsign, "pilot", "Say again, ${Phrase.callsign(p)}"); return }
        val (reply, _) = s.apply(p, cmds)
        if (reply.isNotEmpty()) emit(p.callsign, "pilot", reply)
        pushState()
    }

    private fun onEvent(s: Sim, e: Event) {
        val p = e.plane
        // the other position's traffic talks to the other controller; only conflicts with yours reach you
        if (p.ai && e !is Event.Collision && !(e is Event.SepLoss && !e.other.ai)) return
        val cs = Phrase.callsign(p)
        when (e) {
            is Event.Spawned -> {
                emit(p.callsign, "pilot", s.initialCall(p, s.atis))
                if (s.scenario.tips && s.spawned <= 3) emit(null, "system",
                    "Tip: ${p.callsign} flies the ${p.fsm.star.name}. Vector it (${p.callsign} H270 A40), clear it for the ILS " +
                        "(ILS ${p.expectedRunway}), and hand it to tower (HO) once it is established.")
            }
            is Event.PilotCall -> emit(p.callsign, if (p.emergency != null && e.text.startsWith(p.emergency!!.call)) "emergency" else "pilot", e.text)
            is Event.SepLoss -> emit(null, "alert", "Separation lost: ${p.callsign} / ${e.other.callsign} (−5)")
            is Event.Wake -> emit(p.callsign, "alert", "Wake spacing %.1f NM behind ${e.leader.callsign}, %.0f required (−3)".format(e.gapNm, e.requiredNm))
            is Event.Collision -> emit(null, "alert", "MID-AIR COLLISION ${p.callsign} / ${e.other.callsign}")
            is Event.Changed -> when (e.to) {
                Phase.ESTABLISHED -> emit(p.callsign, "pilot", "$cs, established localiser ${p.fsm.rwy?.id?.let(Phrase::runway)}")
                Phase.GO_AROUND -> emit(p.callsign, "pilot", "$cs, going around, ${p.fsm.goAroundReason}")
                Phase.TCAS_RA -> emit(p.callsign, "pilot", "$cs, TCAS RA")
                Phase.HOLDING -> if (e.from == Phase.GO_AROUND) p.fsm.holdFix?.let {
                    emit(p.callsign, "pilot", "$cs, missed approach completed, entering the hold at ${spokenFix(it.name)}, ${Phrase.level(p.cmdAlt)}, request vectors")
                }
                Phase.VECTORED, Phase.DIRECT, Phase.CLEARED, Phase.INTERCEPTING -> when {
                    e.from == Phase.TCAS_RA -> emit(p.callsign, "pilot", "$cs, clear of conflict, returning to ${Phrase.level(p.cmdAlt)}")
                    e.to == Phase.VECTORED && e.from == Phase.ON_STAR -> emit(p.callsign, "pilot", "$cs, end of STAR, ${Phrase.heading(p.hdg)}, request vectors")
                    e.to == Phase.VECTORED && e.from == Phase.GO_AROUND ->
                        emit(p.callsign, "pilot", "$cs, missed approach completed, maintaining ${Phrase.level(p.cmdAlt)}, request vectors")
                    else -> {}
                }
                Phase.LANDED -> emit(p.callsign, "system", "${p.callsign} landed runway ${p.fsm.rwy?.id}" + if (e.from == Phase.HANDED_OFF) " (+10)" else " without handoff (+5)")
                Phase.LEFT_SECTOR -> emit(p.callsign, "alert", "${p.callsign} left the sector (−10)")
                else -> {}
            }
        }
    }
}

/** End-of-session summary and grade. */
fun summary(s: Sim, reason: String): SummaryMsg {
    val avg = s.spacing.takeIf { it.isNotEmpty() }?.let { l -> l.sumOf { it.first } / l.size }
    val target = s.spacing.takeIf { it.isNotEmpty() }?.let { l -> l.sumOf { it.second } / l.size }
    return SummaryMsg(
        s.scenario.id, s.scenario.name, reason, s.simTime, s.landed, avg, target,
        s.sepLosses, s.goArounds, s.missingHandoffs, s.score, grade(s),
        seed = s.seed.takeIf { s.scenario.timetable.isNotEmpty() }, timed = s.timed,
    )
}

/**
 * S: clean (no separation loss, go-around or missing handoff) and near-full points; then by the share of the
 * best possible score (12 per landing, scaled by the scenario).
 */
fun grade(s: Sim): String {
    if (s.gameOver != null && s.landed == 0) return "D"
    val best = s.landed * 12 * s.scenario.scoreMultiplier
    val ratio = if (best <= 0) 0.0 else s.score / best
    val clean = s.sepLosses == 0 && s.goArounds == 0 && s.missingHandoffs == 0
    return when {
        clean && s.landed >= 2 && ratio >= 0.95 && s.gameOver == null -> "S"
        ratio >= 0.8 -> "A"
        ratio >= 0.6 -> "B"
        ratio >= 0.35 -> "C"
        else -> "D"
    }
}
