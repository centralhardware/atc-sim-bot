package atc

import atc.protocol.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.roundToInt
import kotlin.random.Random

/** How a session was started: with the same values and the same log, it is rebuilt exactly (on the same [SIM_VERSION]). */
@Serializable
data class RunSpec(
    val scenario: String?, val departure: Boolean, val seed: Long?, val rngSeed: Long, val timed: Boolean,
    /** The build that recorded it (display and debugging only). */
    val build: String = "",
    /** The [SIM_VERSION] that recorded it: a replay is exact only on the same version (0: from before versions). */
    val sim: Int = 0,
    val airport: String = DEFAULT_AIRPORT,
)

/** One step of a session's log: [n] ticks of [dt] seconds, or a controller transmission. */
@Serializable
sealed interface LogEntry {
    @Serializable @SerialName("t") data class Ticks(val dt: Double, val n: Int) : LogEntry
    /** [nlu]: what the server's model read, when the deterministic parsers could not (kept so a replay needs no server). */
    @Serializable @SerialName("c") data class Command(val callsign: String?, val text: String, val nlu: List<Cmd>? = null) : LogEntry
}

/**
 * One controller session, independent of where it runs (the server, or the browser): turns the sim's events into
 * radio, and the sim into the protocol's messages. The host owns the clock (it calls [step]), the transport ([out])
 * and storage ([record] sees every tick and command, in order, so replaying them rebuilds the session).
 */
class GameCore(
    air: Airspace,
    private val out: (ServerMsg) -> Unit,
    /** The line parser: short grammar and phrases, plus the NLU model where the host has one. */
    private val parse: (String) -> List<Cmd>? = { parseLine(it) },
    /** The live traffic feed for the LIVE scenario (null where there is none). */
    private val live: () -> LiveSource? = { null },
    private val buildId: String = BUILD_ID,
    private val configure: Sim.() -> Unit = {},
) {
    /** The airport's airspace: changed by [selectAirport], or by a session started elsewhere. */
    var air: Airspace = air; private set
    var sim: Sim? = null; private set
    var speed = 1; private set
    /** Paused: the sim does not tick; commands still apply (clearances, movement frozen). */
    var paused = false; private set
    /** A session is open (started and not ended). */
    var running = false; private set
    var spec: RunSpec? = null; private set
    /** Why the last session ended (null: still open, or closed by the controller). */
    var endReason: String? = null; private set
    /** While true nothing goes out (a log being replayed). */
    var replaying = false
    /** Sees every tick and command of the open session, in order. */
    var record: ((LogEntry) -> Unit)? = null
    /** Called when a session ends (by the controller, the time limit or a game over). */
    var onEnd: (() -> Unit)? = null
    /** Called for each radio transmission sent (not while replaying): the server speaks the pilots' lines. */
    var onRadio: ((RadioMsg) -> Unit)? = null

    private var nextId = 1
    val radio = ArrayDeque<RadioMsg>()

    // ---- out ----

    private var coastlineOf: Pair<String, List<List<List<Double>>>>? = null
    private fun coastline(icao: String) = (coastlineOf?.takeIf { it.first == icao } ?: (icao to Airspace.coastline(icao)).also { coastlineOf = it }).second

    /** Shows [icao] for the next session (ignored while one is open, or for an airport without data). */
    fun selectAirport(icao: String) {
        if (running || !Airspace.known(icao)) return
        if (icao != air.def.icao) { air = Airspace.load(icao); sim = null }
        out(staticMsg())
    }

    fun staticMsg(): StaticMsg { val air = sim?.air ?: air; return StaticMsg(
        sectorNm = SECTOR_NM, build = buildId,
        airport = air.def.icao, iata = air.def.iata, airports = Airspace.airports.map { AirportDto(it.icao, it.iata, it.city) },
        runways = air.runways.map { RunwayDto(it.id, it.thr.x, it.thr.y, it.course, it.active, it.departures) },
        fixes = air.fixes.map { FixDto(it.name, it.pos.x, it.pos.y, it.entry) },
        stars = air.stars.map { s -> StarDto(s.name, s.runway, s.legs.map { it.fix.name }) },
        closedRunways = air.def.closedRunways.map { rw ->
            val a = air.toVec(rw.line.first()[0], rw.line.first()[1]); val b = air.toVec(rw.line.last()[0], rw.line.last()[1])
            ClosedRunwayDto(rw.ref.orEmpty(), a.x, a.y, b.x, b.y)
        },
        coastline = coastline(air.def.icao),
        ground = Ground.shared(air)?.let { g ->
            fun r(v: Double) = (v * 10000).roundToInt() / 10000.0
            GroundMapDto(
                taxiways = g.def.edges.map { e -> val a = g.pos.getValue(e[0]); val b = g.pos.getValue(e[1]); listOf(r(a.x), r(a.y), r(b.x), r(b.y)) },
                runways = g.def.runways.map { rw -> rw.line.map { air.toVec(it[0], it[1]).let { v -> listOf(r(v.x), r(v.y)) } } },
                stands = g.stands.map { StandDto(it.ref, r(it.pos.x), r(it.pos.y)) },
                aprons = g.def.aprons.map { a -> a.map { air.toVec(it[0], it[1]).let { v -> listOf(r(v.x), r(v.y)) } } },
                terminals = g.def.terminals.map { t -> t.outline.map { air.toVec(it[0], it[1]).let { v -> listOf(r(v.x), r(v.y)) } } },
            )
        },
        credits = listOf("Ground layout: OpenStreetMap contributors (ODbL)", "ADS-B data: adsb.lol (ODbL)", "Weather: aviationweather.gov", "Coastline: Natural Earth", air.def.credit),
        scenarios = Scenario.at(air.def.icao).map { ScenarioDto(it.id, it.name, it.description, it.timeLimitMin, it.timetable.isNotEmpty()) },
        approaches = air.approaches.filter { air.runway(it.runway) != null }.map { a ->
            val legs = (a.transitions.values.flatten() + a.final).distinctBy { it.fix.name }
            ApproachDto(
                a.name, a.runway,
                paths = a.transitions.values.map { t -> (t + a.final).map { it.fix.name } },
                alts = legs.mapNotNull { l -> l.altFt?.let { l.fix.name to it } }.toMap(),
                missedFix = a.missedFix.name, missedAlt = a.missedAltFt, holdInbound = a.holdInbound, holdLeft = a.holdLeft,
            )
        },
    ) }

    /** Departures not yet airborne, in take-off order (furthest along first), and tower's open gap requests. */
    fun towerDto(s: Sim) = TowerDto(
        queue = s.planes.filter { it.taxiOut != null && !it.phase.terminal }
            .sortedByDescending { it.taxiOut!!.stage.ordinal }
            .map { p ->
                val m = p.taxiOut!!
                TowerDepDto(p.callsign, m.rwy.id, m.stage.name, if (p.release == ReleaseState.NONE) "" else p.release.name,
                    if (m.stage == TaxiOutStage.HOLDING) (s.simTime - m.holdingSince).roundToInt() else 0)
            },
        gaps = s.gapRequests.map { GapDto(it.rwy, it.after, it.nm, it.dep) },
        stopped = s.departuresStopped,
    )

    fun stateMsg(): StateMsg {
        val s = sim ?: return StateMsg(running = false, speed = speed, paused = paused)
        return StateMsg(
            running = running, speed = speed, paused = paused,
            ground = groundDtos(s),
            tower = towerDto(s),
            live = if (s.isLive) "LIVE %s · %s".fmt(utcClock(), s.liveStatus ?: "connecting") else null,
            scenario = s.scenario.id, timeLeftS = s.scenario.timeLimitMin?.takeIf { s.timed }?.let { (it * 60 - s.simTime).coerceAtLeast(0.0) },
            time = s.simTime, score = s.score, landed = s.landed, info = s.atis, windGust = s.windGustKt?.roundToInt(), visibility = s.fieldVisibilityM(), ceiling = s.fieldCeilingFt(),
            windFrom = s.windFrom.roundToInt(), windKt = s.windKt.roundToInt(), qnh = s.qnh,
            gameOver = s.gameOver,
            conflicts = s.conflicts.map { listOf(it.first, it.second) },
            runwayBusy = s.runwayBusyUntil.filter { it.value > s.simTime }.mapValues { it.value - s.simTime },
            notes = s.log.toList(),
            weather = weatherDtos(s),
            planes = planeDtos(s),
        )
    }

    /** The aircraft on the airport, as the ground view shows them: arrivals by their stand, departures by their runway. */
    fun groundDtos(s: Sim): List<GroundAcDto> =
        s.planes.mapNotNull { p -> p.ground?.takeIf { it.stage != GroundStage.GONE }?.let { m ->
            GroundAcDto(p.callsign, p.type.code, p.pos.x, p.pos.y, p.hdg, m.stage.name, m.stand.ref) } } +
            s.planes.mapNotNull { p -> p.taxiOut?.let { m -> GroundAcDto(p.callsign, p.type.code, p.pos.x, p.pos.y, p.hdg, m.stage.name, m.rwy.id) } }

    /** The planes as the scope shows them. */
    fun planeDtos(s: Sim): List<PlaneDto> = s.active().map { p ->
                PlaneDto(
                    cs = p.callsign, spoken = Phrase.callsign(p), type = p.type.code, heavy = p.type.heavy,
                    x = p.pos.x, y = p.pos.y, alt = p.alt, hdg = p.hdg, ias = p.ias, gs = p.vel.len() * 3600, vs = p.vs,
                    phase = p.phase.name, label = s.stateLabel(p),
                    cmdHdg = p.cmdHdg, cmdAlt = p.cmdAlt, cmdIas = p.cmdIas,
                    star = if (p.departure) p.sid?.name ?: "" else p.fsm.star.name, origin = route(p), rwy = p.fsm.rwy?.id ?: p.expectedRunway, approach = p.approachName, departure = p.departure, ai = p.ai, emergency = p.emergency?.label,
                )
            }

    /** The weather radar contours. */
    fun weatherDtos(s: Sim): List<WxContourDto> =
        WxLevel.entries.flatMap { lv -> s.weather.mapNotNull { c -> c.contour(lv)?.let { pts -> WxContourDto(lv.ordinal + 1, pts.map { listOf(it.x, it.y) }) } } }

    /** "HH:MMZ" now (the live feed's clock). */
    private fun utcClock(): String {
        val minOfDay = (nowMs() / 60_000) % (24 * 60)
        return "%02d:%02dZ".fmt(minOfDay / 60, minOfDay % 60)
    }

    /** "SIN→KUL" for an arrival at KUL, "KUL→SIN" for a departure; empty when unknown. */
    private fun route(p: Plane): String = when {
        p.departure -> p.dest.takeIf { it.isNotEmpty() }?.let { "${air.def.iata}→${air.iata(it)}" }
        else -> p.origin.takeIf { it.isNotEmpty() }?.let { "${air.iata(it)}→${air.def.iata}" }
    }.orEmpty()

    fun pushState() {
        if (replaying) return
        pushScore()
        out(stateMsg())
    }

    private var scoreSent = 0
    /** Score changes not sent yet. */
    private fun pushScore() {
        val ev = sim?.scoreEvents ?: return
        if (ev.size > scoreSent) { out(ScoreMsg(ev.subList(scoreSent, ev.size).toList())); scoreSent = ev.size }
    }
    /** All score changes so far (for a UI that joins late, or after a replay); later ones follow as they happen. */
    fun scoreHistory(): ScoreMsg = ScoreMsg(sim?.scoreEvents.orEmpty().toList()).also { scoreSent = it.events.size }

    /** For a client that (re)connects: geometry, state and the recent radio log. */
    fun hello(): List<ServerMsg> = listOf(staticMsg(), stateMsg()) + radio

    fun emit(cs: String?, from: String, text: String) {
        val m = RadioMsg(sim?.simTime ?: 0.0, from, text, cs, id = nextId++)
        radio.addLast(m); while (radio.size > 500) radio.removeFirst()
        if (replaying) return
        out(m)
        onRadio?.invoke(m)
    }

    fun error(text: String) { if (!replaying) out(ErrorMsg(text)) }

    // ---- session ----

    /** A new spec for a fresh session (its seeds drawn from [rnd]). */
    fun newSpec(scenarioId: String?, position: Position, seed: Long?, timed: Boolean, rnd: Random) =
        RunSpec(scenarioId, position == Position.DEPARTURE, seed, rnd.nextLong(), timed, buildId, SIM_VERSION, air.def.icao)

    /** Opens a session from [spec] (a fresh one, or one about to be replayed). */
    fun start(spec: RunSpec): Sim {
        if (spec.airport != air.def.icao) air = Airspace.load(spec.airport)
        val sc = if (spec.scenario == null) Scenario.CLASSIC else Scenario.byId(spec.scenario)
        val position = if (spec.departure) Position.DEPARTURE else Position.APPROACH
        val r = Random(spec.rngSeed)
        val s = Sim(air, r, sc, departures = true, seed = spec.seed ?: (r.nextLong(1, 1_000_000_000L)),
            live = if (sc.source == "live") live() else null, position = position, aiOthers = true, timed = spec.timed, flowFromWind = true)
            .apply { variedReadbacks = true; towerCoordination = true }.apply(configure)
        sim = s; this.spec = spec; running = true; paused = false; scoreSent = 0; endReason = null
        radio.clear()
        s.atisIdx = s.rnd.nextInt(4)
        emit(null, "system", if (position == Position.DEPARTURE) "${air.def.departureCall} open. Departures off ${s.air.runways.filter { it.departures }.joinToString(" and ") { it.id }} on their SIDs; arrivals are worked by Approach (dimmed)."
            else "${air.def.approachCall} open. Runways ${s.air.runways.filter { it.active && s.air.stars.any { st -> st.runway == it.id } }.joinToString(" and ") { it.id }}, information ${s.atis}. Departures are worked by Departure (dimmed).")
        if (!replaying) out(staticMsg()) // the session's runway direction
        pushState()
        return s
    }

    /** Replays a log on the session just opened with [start]: nothing goes out meanwhile. */
    fun replay(log: List<LogEntry>) {
        val s = sim ?: return
        replaying = true
        try {
            for (e in log) when (e) {
                is LogEntry.Ticks -> repeat(e.n) { if (sim === s && running) step(e.dt) }
                is LogEntry.Command -> if (sim === s && running) command(e.callsign, e.text, e.nlu)
            }
        } finally { replaying = false }
    }

    fun stop() = end(null)

    fun end(reason: String?, failed: Boolean = true) {
        val s = sim ?: return
        if (!running) return
        endReason = reason ?: "Closed by the controller"
        emit(null, "system", (reason?.let { if (failed) "$it. GAME OVER. " else "$it. " } ?: "") + "Approach closed. Final score ${s.score}, ${s.landed} landed.")
        if (!replaying) { pushScore(); out(summary(s, reason ?: "Closed by the controller")) }
        running = false
        onEnd?.invoke()
        pushState()
    }

    fun setPaused(p: Boolean, announce: Boolean = true) {
        if (paused == p) return
        paused = p
        if (sim != null && running && announce) emit(null, "system", if (p) "Simulation paused." else "Simulation resumed.")
        pushState()
    }

    fun setSpeed(v: Int) {
        if (v !in setOf(1, 2, 4)) return error("speed must be 1, 2 or 4")
        speed = v
        pushState()
    }

    /** One tick of [dt] sim seconds. */
    fun step(dt: Double) {
        val s = sim ?: return
        if (!running) return
        record?.takeIf { !replaying }?.invoke(LogEntry.Ticks(dt, 1))
        for (e in s.tick(dt)) onEvent(s, e)
        pushState()
        s.metarNote?.let { emit(null, "system", it); s.metarNote = null }
        s.systemNotes.forEach { emit(null, "system", it) }; s.systemNotes.clear()
        s.towerNotes.forEach { (cs, t) -> emit(cs, "tower", t) }; s.towerNotes.clear()
        s.gameOver?.let { end(it) }
        s.finished?.let { end(it, failed = false) }
    }

    /** The instruction part of a transmission (without the callsign), as [command] will parse it; null if no such plane. */
    fun lineOf(callsign: String?, text: String): String? {
        val s = sim ?: return null
        val split = splitCallsign(text, air)
        val p = s.find(callsign ?: split?.first ?: text.substringBefore(' ')) ?: return null
        return when {
            callsign == null && split != null -> split.second
            callsign == null -> text.substringAfter(' ', "")
            split != null && split.first.equals(p.callsign, true) -> split.second
            else -> text
        }
    }

    /**
     * The departure on the ground (not yet flying, so [Sim.find] doesn't know it) that [text] is about, and the words after
     * its callsign: named in the text, even with another aircraft selected; else the selected one; else, for a bare
     * "released", the only one tower is asking about. Null when it is about none.
     */
    private fun towerLine(s: Sim, callsign: String?, text: String): Pair<Plane, String>? {
        val onGround = s.planes.filter { it.taxiOut != null && !it.phase.terminal }
        fun named(cs: String) = onGround.firstOrNull { it.callsign.equals(cs, ignoreCase = true) }
        val line = text.trim()
        splitCallsign(line, air)?.let { (cs, rest) -> named(cs)?.let { return it to rest } }
        named(line.substringBefore(' '))?.let { return it to line.substringAfter(' ', "") }
        callsign?.let(::named)?.let { return it to line }
        if (parse(line)?.takeIf { it.isNotEmpty() }?.all { it == Cmd.Release || it == Cmd.NoRelease } != true) return null
        return onGround.filter { it.release == ReleaseState.REQUESTED }.singleOrNull()?.let { it to line }
    }

    /**
     * A controller transmission. [callsign] may be null: then the text must start with one. [nlu]: the server model's
     * reading of the line, used when [parse] can't read it.
     */
    fun command(callsign: String?, text: String, nlu: List<Cmd>? = null) {
        val s = sim ?: return error("no session, press Start")
        if (!running) return error("no session, press Start")
        record?.takeIf { !replaying }?.invoke(LogEntry.Command(callsign, text, nlu))
        // to tower: "tower, stop departures" / "TWR STOP", or such a line with no callsign
        val toTower = TOWER_PREFIX.find(text.trim())
        val split = splitCallsign(text, air)
        val cs = callsign ?: split?.first ?: text.substringBefore(' ')
        fun stopOrResume(line: String, cmds: List<Cmd>) {
            emit(null, "atc", "Tower, ${line.trim()}")
            emit(null, "tower", s.setDeparturesStopped(cmds.last() == Cmd.StopDepartures))
            pushState()
        }
        fun isStopResume(c: List<Cmd>?) = c != null && c.isNotEmpty() && c.all { it == Cmd.StopDepartures || it == Cmd.ResumeDepartures }
        if (toTower != null || (callsign == null && s.find(cs) == null)) {
            val line = toTower?.let { text.trim().substring(it.range.last + 1) } ?: text.trim()
            val cmds = parse(line)
            if (isStopResume(cmds)) return stopOrResume(line, cmds!!)
            if (toTower != null) return error("tower takes: stop departures, resume departures; or <callsign> released / not released")
        }
        // a departure still on the ground is tower's: the only thing to say about it is the answer to its release request
        towerLine(s, callsign, text)?.let { (dep, line) ->
            val cmds = parse(line).orEmpty()
            if (isStopResume(cmds)) return stopOrResume(line, cmds)
            val answer = cmds.lastOrNull().takeIf { it == Cmd.Release || it == Cmd.NoRelease }
                ?: return error("${dep.callsign} is on the ground with tower: REL (released) or NREL (not released)")
            emit(dep.callsign, "atc", "Tower, ${dep.callsign} ${if (answer == Cmd.Release) "released" else "not released"}")
            emit(dep.callsign, "tower", s.answerRelease(dep, answer == Cmd.Release))
            return pushState()
        }
        val p = s.find(cs) ?: return error("unknown callsign $cs")
        // a line for tower typed with an aircraft selected
        lineOf(callsign, text)?.let { l -> parse(l)?.let { l to it } }?.takeIf { (_, c) -> c.isNotEmpty() && c.all { it is TowerCmd } }?.let { (l, cmds) ->
            if (isStopResume(cmds)) return stopOrResume(l, cmds)
            return error("no departure is waiting for a release" + if (s.planes.any { it.release == ReleaseState.REQUESTED && it.taxiOut != null }) " by that name: say which one" else "")
        }
        if (p.ai) return error("${p.callsign} is not on your frequency (${if (p.departure) "Departure" else "Approach"}; switch position before starting)")
        val line = lineOf(callsign, text) ?: return
        emit(p.callsign, "atc", "${Phrase.callsign(p)}, ${line.trim()}")
        val cmds = parse(line) ?: nlu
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
            is Event.Wake -> emit(p.callsign, "alert", "Wake spacing %.1f NM behind ${e.leader.callsign}, %.0f required (−3)".fmt(e.gapNm, e.requiredNm))
            is Event.Collision -> emit(null, "alert", "MID-AIR COLLISION ${p.callsign} / ${e.other.callsign}")
            is Event.Changed -> when (e.to) {
                Phase.ESTABLISHED -> emit(p.callsign, "pilot", "$cs, established localiser ${p.fsm.rwy?.id?.let(Phrase::runway)}")
                Phase.GO_AROUND -> {
                    emit(p.callsign, "pilot", "$cs, going around, ${p.fsm.goAroundReason}")
                    // sent around after the handoff: tower says why and gives it back
                    if (e.from == Phase.HANDED_OFF) emit(p.callsign, "tower",
                        "Tower: ${p.callsign} going around, ${p.fsm.goAroundReason}; runway heading, ${Phrase.level(p.cmdAlt)}, back to you")
                }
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
        seed = s.seed.takeIf { s.scenario.timetable.isNotEmpty() }, timed = s.timed, events = s.scoreEvents.toList(),
        flights = s.planes.filter { !it.ai && it.stats.trackNm > 0 }.map { p ->
            FlightDebriefDto(
                p.callsign, p.departure, s.scoreEvents.filter { it.cs.firstOrNull() == p.callsign }.sumOf { it.delta },
                p.stats.trackNm.roundToInt(), p.stats.nominalNm?.roundToInt(), p.stats.delayS.roundToInt(), p.stats.instructions,
                p.stats.levelOffs, p.phase.name,
            )
        },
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

private val TOWER_PREFIX = Regex("^(?:tower|twr)\\b[,\\s]*", RegexOption.IGNORE_CASE)
