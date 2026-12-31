package atc

import kotlin.math.*
import kotlin.random.Random

const val GS_FT_PER_NM = 318.4 // 3° glideslope
/** Visual approach: field in sight within this range; final joined between MIN and MAX, aiming for JOIN. */
const val VISUAL_RANGE_NM = 20.0
const val VISUAL_JOIN_MIN_NM = 3.0
const val VISUAL_JOIN_NM = 4.0
const val VISUAL_JOIN_MAX_NM = 5.0
/** Mean time between spontaneous wind shifts; the tailwind limit on the runways in use. */
const val WIND_SHIFT_MEAN_S = 1800.0
const val TAILWIND_LIMIT_KT = 10.0
/** A generated arrival's STAR entry lies within this of the bearing to its origin. */
const val ORIGIN_STAR_MAX_DEG = 45.0
const val SECTOR_NM = 100.0 // real STAR entry fixes lie up to ~93 NM out
const val LATERAL_SEP_NM = 3.0
const val VERTICAL_SEP_FT = 1000.0
const val TRANSITION_ALT = 11000
const val MISSED_APPROACH_ALT = 3000.0
/** At or below this no crew deviates for weather: it is on the approach, or just off the runway. */
const val MIN_DEVIATION_ALT = 4000.0
/** Cleared for an approach, a crew still avoids weather on the STAR farther than this from the threshold, not closer. */
const val APPROACH_NO_DEVIATION_NM = 20.0
const val COLLISION_NM = 0.1
const val COLLISION_FT = 100.0
const val TCAS_LOOKAHEAD_S = 35.0
const val TCAS_NM = 0.5
const val TCAS_FT = 600.0
const val WAKE_GA_MARGIN_NM = 1.5
const val RUNWAY_OCCUPANCY_S = 55.0
const val TAXI_KT = 18.0
/** Speed turning off the runway: on an exit at an ordinary angle, and on a rapid exit (kept until clear of the runway). */
const val EXIT_KT = 25.0
const val RAPID_EXIT_KT = 45.0
/** An exit leaving the runway at up to this angle is a rapid one. */
const val RAPID_EXIT_DEG = 45.0
/** With the exit still far down the runway the rollout holds this speed until it has to brake for the exit. */
const val ROLLOUT_COAST_KT = 60.0
/** Braking on the rollout and after a rapid exit. */
const val BRAKE_KT_S = 2.2
/** Tower sends a handed-off follower around this far outside the in-trail minimum, before it is lost. */
const val TOWER_GA_MARGIN_NM = 0.3
/** At least this long between two windshear go-arounds. */
const val WINDSHEAR_GAP_S = 900.0
/** Instructions per arrival before each further one costs a point (back-and-forth headings add up). */
const val INSTRUCTION_BUDGET = 6
/** Tower holds a departure while an arrival is this close to the threshold on final. */
/** An arrival this close to the threshold with the runway occupied goes around. */
const val RUNWAY_CHECK_NM = 1.0
/** The same with the aircraft ahead already turning off the runway: tower lets the arrival continue this close in. */
const val RUNWAY_LATE_CHECK_NM = 0.5
/** Tower's margin on its own release prediction: the runway must be free this long before the arrival is at [RUNWAY_CHECK_NM]. */
const val RELEASE_MARGIN_S = 10.0
const val LINEUP_KT = 10.0
const val ROLL_ACCEL_KT_S = 4.0
/** Approach speed tower assumes when sizing a gap. */
const val FINAL_KT = 150.0
/** A release request unanswered this long costs a point (once); a "hold" is asked again after [RELEASE_REASK_S]. */
const val RELEASE_ANSWER_S = 120.0
const val RELEASE_REASK_S = 180.0
/** A scenario departure starts at its stand this long before its recorded take-off time. */
const val TAXI_OUT_LEAD_S = 360.0
/** Time at the stand before it starts to taxi. */
const val STAND_DWELL_S = 120.0
const val EMERGENCY_RATE = 0.03
const val IDLE_CALL_S = 150.0
/** Optional pilot calls (requests, ride reports) share one slot this often across the frequency. */
const val OPTIONAL_GAP_S = 20.0
/** A departure asks for higher only after sitting level this long. */
const val LEVEL_BEFORE_REQUEST_S = 90.0
/** Per-second chances: a ride report from a plane in the mid levels, a request for high speed on the STAR. */
const val RIDE_REPORT_P = 0.0002
const val HIGH_SPEED_P = 0.0008
/** A crew does not ask for descent this soon after its first call or its last exchange with the controller. */
const val DESCENT_REQUEST_IDLE_S = 40.0
/** A refused request is not repeated for this long. */
const val REFUSED_REQUEST_S = 240.0

class Plane(
    val callsign: String, val telephony: String, val type: TypeDef,
    var pos: Vec, var alt: Double, var hdg: Double, var ias: Double,
    star: Star,
    val origin: String = "",
) {
    val fsm = PlaneFsm(star)
    val phase get() = fsm.phase
    // ATC-commanded targets; the state decides which of them the physics uses
    var cmdHdg = hdg
    var turnDir: Char? = null
    var cmdAlt = alt
    var cmdIas = ias
    var vs = 0.0 // ft/min, for the trend arrow
    var vel = Vec(0.0, 0.0) // ground velocity, NM/s
    var topicId: Long? = null
    // ATC-assigned level/speed override the STAR constraints
    // vertical and speed modes live in the machine; these change them only through its events
    var altAssigned: Boolean
        get() = fsm.vertical == VerticalMode.ASSIGNED
        set(v) { fsm.process(if (v) AssignAltEvent else ReleaseAltEvent) }
    var speedAssigned: Boolean
        get() = fsm.speedAssigned
        set(v) { fsm.process(if (v) AssignSpeedEvent else ReleaseSpeedEvent) }
    // pilot-initiated calls
    var lastAtcAt = 0.0
    var lastRequestAt = 0.0
    // The radio state lives in the machine's radio region; these read it and change it only through its events.
    var levelReported: Boolean
        get() = !fsm.levelReportDue
        set(v) { fsm.process(if (v) LevelReportedEvent else LevelReportDueEvent) }
    private fun call(c: RadioCall, v: Boolean) { fsm.process(if (v) CallMadeEvent(c) else ReArmEvent(c)) }
    var runwayInSight: Boolean get() = fsm.made(RadioCall.RUNWAY_IN_SIGHT); set(v) = call(RadioCall.RUNWAY_IN_SIGHT, v)
    var askedHighSpeed: Boolean get() = fsm.made(RadioCall.HIGH_SPEED); set(v) = call(RadioCall.HIGH_SPEED, v)
    var rideReported: Boolean get() = fsm.made(RadioCall.RIDE_REPORT); set(v) = call(RadioCall.RIDE_REPORT, v)
    var askedDirect: Boolean get() = fsm.made(RadioCall.DIRECT); set(v) = call(RadioCall.DIRECT, v)
    var askedDeviation: Boolean get() = fsm.made(RadioCall.DEVIATION); set(v) = call(RadioCall.DEVIATION, v)
    var askedDescent: Boolean get() = fsm.made(RadioCall.DESCENT); set(v) = call(RadioCall.DESCENT, v)
    var askedHigherAt: Double? get() = fsm.askedHigherAt; set(v) { fsm.process(HigherAskedEvent(v)) }
    /** The plane's last unanswered request, and until when it won't ask again after being refused. */
    val pendingRequest: String? get() = fsm.requestText
    val requestBlockedUntil: Double get() = fsm.requestBlockedUntil
    /** Since when the plane has sat level at its cleared level (physics timing). */
    var levelSince = 0.0
    var emergency: Emergency? = null
    /** Cleared via the STAR and not vectored since: the crew turns onto the localiser on its own. */
    var ownIntercept = false
    /** Cleared for the ILS on a heading that never meets the localiser: the crew has said so (once per heading). */
    var noInterceptCalled = false
    /** Fixes still to fly after the current direct ("DCT PUGER KK801"). */
    val route = ArrayDeque<Fix>()
    private fun due(c: DueCall, v: Boolean) { fsm.process(if (v) CallDueEvent(c) else DueCallMadeEvent(c)) }
    /** Reached the end of a direct with no further clearance. */
    var wantsRouting: Boolean get() = fsm.due(DueCall.FURTHER_ROUTING); set(v) = due(DueCall.FURTHER_ROUTING, v)
    /** Pending weather deviation request: degrees and side. */
    var devRequest: Pair<Int, Char>?
        get() = fsm.devRequest
        set(v) { fsm.process(v?.let { DevRequestEvent(it.first, it.second) } ?: DevAnsweredEvent) }
    /** The strongest weather on this short final the windshear chance was already drawn for. */
    var windshearDrawn: WxLevel? = null
    var devHdg = 0.0
    var devDeg = 0
    var devDir = 'L'
    var devStart = 0.0
    var devResumeFix: Fix? = null
    var clearOfWeather: Boolean get() = fsm.due(DueCall.CLEAR_OF_WEATHER); set(v) = due(DueCall.CLEAR_OF_WEATHER, v)
    /** Expedited climb/descent: minimum rate in fpm (0 = just 1.6x normal), until the level is reached. */
    var expediteFpm: Double? = null
    /** The approach the plane is cleared for, as shown on the strip. */
    var approachName: String? = null
    /** Racetrack state: the hold being flown, whether the fix was reached, end of the current outbound leg. */
    var orbitDir = 'L'
    var orbitCount: Int? = 1
    var orbitTurned = 0.0
    var orbitComplete: Boolean get() = fsm.due(DueCall.ORBIT_COMPLETE); set(v) = due(DueCall.ORBIT_COMPLETE, v)
    /** A departure: scored on leaving the sector high, not on landing. */
    var departure = false
    /** Cleared to descend via the STAR (published altitudes and speeds), with an optional floor and fixed speed. */
    /** How the current hold is being entered; DIRECT once established in the racetrack. */
    var holdEntry = HoldEntry.DIRECT
    var viaStar: Boolean
        get() = fsm.vertical == VerticalMode.VIA_STAR
        set(v) { fsm.process(if (v) ViaStarEvent else ReleaseViaEvent) }
    /** After landing: rollout, taxi-in and parking. */
    var ground: GroundMove? = null
    /** What the debrief and the efficiency scoring need: miles flown, level-offs, delay, instructions. */
    val stats = FlightStats()
    /** Before take-off: at the stand, taxiing out, holding short, lining up and rolling. */
    var taxiOut: TaxiOut? = null
    /** Tower's release request for this departure, when it needs one (see [Sim.needsRelease]). */
    var release = ReleaseState.NONE
    var releaseAskedAt = 0.0
    var releasePenalised = false
    /** The scenario's auto "descend via STAR" has been applied (on the plane's first tick). */
    var viaStarInit: Boolean
        get() = fsm.vertical != VerticalMode.INIT
        set(v) { if (v) fsm.process(VerticalInitEvent(false)) }
    var viaFloor: Double? = null
    var viaSpeed: Double? = null
    /** When the last pilot report went out unacknowledged. */
    var pendingReportAt: Double?
        get() = fsm.reportSentAt
        set(v) { fsm.process(if (v != null) ReportSentEvent(v) else ReportAckEvent) }
    /** The instruction the pilot misheard (and is flying wrongly) until corrected. */
    var misheard: Cmd?
        get() = fsm.misheard
        set(v) { fsm.process(if (v != null) MisheardEvent(v) else ReadbackCorrectEvent) }
    var exitBearing = 0.0
    /** A departure's destination (ICAO), if known. */
    var dest = ""
    /** The SID being flown (null once vectored off it), the next leg, and whether it reached the end on climb. */
    var sid: Star? = null
    var sidLeg = 0
    var sidDone = false
    /** Worked by the other (AI) controller position: shown dimmed, no radio to the player, never scored. */
    val ai get() = fsm.ai
    /** Runway from an "expect approach" instruction; until then the STAR's runway. */
    var expectRwy: String? = null
    /** The crew has reported the field in sight (a visual approach may be cleared), or owes that report. */
    var fieldInSight = false
    /** A new ATIS is out: the crew reports having it at this sim time. */
    var atisReportAt: Double? = null
    var fieldReportDue = false
    val expectedRunway get() = expectRwy ?: fsm.star.runway

    /** Distance before the threshold along the approach course, and cross-track (positive = right of centreline). */
    fun ilsGeometry(r: Runway): Pair<Double, Double> {
        val rel = pos - r.thr
        val u = unit(r.course)
        return -(rel.x * u.x + rel.y * u.y) to (rel.x * u.y - rel.y * u.x)
    }
}

enum class Emergency(val call: String, val label: String) {
    FUEL("PAN PAN, PAN PAN, PAN PAN", "PAN"),
    MEDICAL("MAYDAY, MAYDAY, MAYDAY", "MAYDAY"),
}

fun altLabel(ft: Double): String {
    val h = (ft / 100).roundToInt()
    return if (ft >= TRANSITION_ALT) "FL%03d".fmt(h) else "A%03d".fmt(h)
}

/** State changes the bot turns into Telegram messages. */
sealed interface Event {
    val plane: Plane
    data class Spawned(override val plane: Plane, val fix: String) : Event
    data class PilotCall(override val plane: Plane, val text: String) : Event
    data class Changed(override val plane: Plane, val from: Phase, val to: Phase) : Event
    data class SepLoss(override val plane: Plane, val other: Plane) : Event
    data class Collision(override val plane: Plane, val other: Plane) : Event
    data class Wake(override val plane: Plane, val leader: Plane, val gapNm: Double, val requiredNm: Double) : Event
}

enum class Position { APPROACH, DEPARTURE }

/** A departure's release, when tower has to ask for one. */
enum class ReleaseState { NONE, REQUESTED, RELEASED, HELD }

/** Tower asked for a gap of [nm] behind [after] on [rwy] to get [dep] away; scored when [after] lands. */
data class GapRequest(val rwy: String, val after: String, val nm: Int, val dep: String, val at: Double)

private const val ILS_REQUEST_NM = 20.0

class Sim(baseAir: Airspace, val rnd: Random = Random.Default, val scenario: Scenario = Scenario.CLASSIC, val departures: Boolean = false,
          /** Varies a recorded timetable per session; 0 = the exact recording. */
          val seed: Long = 0,
          /** Real traffic for a live scenario (source "live"); null or down = the generated flow. */
          val live: LiveSource? = null,
          /** The player's position; with [aiOthers] the other side's traffic is flown by the AI controller. */
          val position: Position = Position.APPROACH, val aiOthers: Boolean = false,
          /** Timed: the scenario's time limit ends the session (score runs). Untimed: it runs until stopped. */
          val timed: Boolean = true,
          /** Picks the runway direction from a random session wind; off, it is always the primary one (KUL: the 32s). */
          val flowFromWind: Boolean = false) {
    /** Session wind: direction it blows from (true) and speed. Within about 36° of either landing
     *  direction, at random with [flowFromWind] (monsoon-like); without, always the primary one. */
    var windFrom = norm360((if (flowFromWind && rnd.nextBoolean()) baseAir.otherTrack else baseAir.primaryTrack) - 36.0 + rnd.nextInt(0, 61))
    var windKt = scenario.windKtMin + rnd.nextDouble() * (scenario.windKtMax - scenario.windKtMin)
    /** Runway direction for the session, from the wind it opens with: into the wind; true = the other direction (KUL: the 14s). */
    val otherFlow = baseAir.windFavoursOther(windFrom)
    /** The airspace with the session's runways in use (and only their STARs and SIDs). */
    val air: Airspace = baseAir.withFlow(otherFlow)
    val isLive get() = scenario.source == "live"
    /** Feed state for the UI: "ok" or why the generated flow is running instead. */
    var liveStatus: String? = null
    private val liveSeen = mutableMapOf<String, Double>()   // hex → last distance
    private val liveSpawned = mutableSetOf<String>()
    private var liveFirst = true
    /** The METAR last applied (the feed refreshes it every 10 minutes; each new one is applied). */
    private var metarRaw: String? = null
    val liveTraffic by lazy { LiveTraffic(air) }
    val timetable = scenario.sessionTimetable(seed, air)
    val planes = mutableListOf<Plane>()
    /** Changed only through [award], which also records the [scoreEvents]. */
    var score = 0; private set
    /** Every score change, in order: their deltas add up to [score]. */
    val scoreEvents = mutableListOf<atc.protocol.ScoreEventDto>()

    /** The one way the score changes: [delta] for [reason], with a line for the notes and the score log. */
    private fun award(delta: Int, reason: String, planes: List<Plane>, text: String) {
        score += delta
        scoreEvents += atc.protocol.ScoreEventDto(simTime, delta, reason, planes.map { it.callsign }, text)
        note("$text ${if (delta > 0) "+$delta" else "−${-delta}"}")
    }
    var landed = 0
    var simTime = 0.0
    var nextSpawn = 0.0
    val conflicts = mutableSetOf<Pair<String, String>>()
    val wakeConflicts = mutableSetOf<Pair<String, String>>()
    val runwayBusyUntil = mutableMapOf<String, Double>()
    var gameOver: String? = null
    private var lastWindshearAt = Double.NEGATIVE_INFINITY
    private val randomQnh = 1007 + rnd.nextInt(0, 8)
    val qnh get() = qnhOverride ?: randomQnh
    val log = ArrayDeque<String>()

    fun active() = planes.filter { !it.phase.terminal && it.ground == null && it.taxiOut == null }
    fun find(cs: String) = active().firstOrNull { it.callsign.equals(cs, ignoreCase = true) }
    fun note(s: String) { log.addFirst(s); while (log.size > 4) log.removeLast() }

    var readbackErrorRate = scenario.readbackErrorRate
    /** Set when the session ends without failing: time limit reached, all training arrivals done. */
    var finished: String? = null
    // ---- session statistics for the end-of-session summary ----
    var spawned = 0
    var goArounds = 0
    var sepLosses = 0
    var missingHandoffs = 0
    /** On each landing: the next arrival's distance on final, and the spacing it needed. */
    val spacing = mutableListOf<Pair<Double, Double>>()
    private var waveLeft = 0
    private var nextWave = scenario.wavePeriodS.takeIf { it > 0 } ?: Double.MAX_VALUE
    private var guaranteedEmergencyDone = false
    private var timetableNext = 0

    /** A callsign from the airline's flight-number pattern in airspace.json, unique in this session. */
    fun newCallsign(a: AirlineDef): String {
        val fn = a.flightNumbers ?: FlightNumbersDef(listOf(listOf(1, 999, 1)))
        repeat(50) {
            val pick = rnd.nextInt(fn.ranges.sumOf { it[2] })
            var acc = 0
            val r = fn.ranges.first { acc += it[2]; pick < acc }
            val suffix = if (rnd.nextDouble() < fn.suffixShare) ('A' + rnd.nextInt(26)).toString() else ""
            val n = rnd.nextInt(r[0], r[1] + 1).toString().let { if (suffix.isNotEmpty()) it.take(3) else it }
            val cs = a.icao + n + suffix
            if (planes.none { it.callsign == cs }) return cs
        }
        return a.icao + rnd.nextInt(1000, 9999)
    }
    private var depNext = 0
    private var nextDeparture = 30.0
    var departed = 0

    /**
     * A departure off [rwyId] (or an active runway). [fromStand] with ground data: it starts at a stand and taxis out,
     * and is on the scope from its lift-off; otherwise it is already airborne at 1500 ft past the far end.
     */
    fun spawnDeparture(callsign: String? = null, typeCode: String? = null, rwyId: String = "", exit: Double? = null, fromStand: Boolean = false): Plane? {
        val rwy = air.runways.firstOrNull { it.id == rwyId && (it.active || it.departures) } ?: departureRunway()
        val airline = air.def.airlines.flatMap { a -> List(a.weight) { a } }.random(rnd)
        val icao = callsign?.takeWhile { it.isLetter() } ?: airline.icao
        val known = air.def.airlines.firstOrNull { it.icao == icao }
        var cs = callsign ?: newCallsign(airline)
        if (planes.any { it.callsign == cs && !it.phase.terminal }) return null
        val code = typeCode ?: (known ?: airline).types.random(rnd)
        val heavy = Regex("A33|A34|A35|A38|B74|B77|B78|B76").containsMatchIn(code)
        val perf = air.types[code] ?: air.types.values.first { it.heavy == heavy }
        val type = if (perf.code == code) perf else perf.copy(code = code)
        val u = unit(rwy.course)
        val p = Plane(cs, known?.telephony ?: icao.map { phonetic(it) }.joinToString(" "), type,
            Vec(rwy.thr.x + u.x * 2.5, rwy.thr.y + u.y * 2.5), 1500.0, rwy.course, 180.0, air.stars.first())
        p.departure = true
        // generated: its destination from the airline's network sets the way out; a recorded one keeps its real exit
        if (exit == null) p.dest = weighted((known ?: airline).routes).orEmpty()
        p.exitBearing = exit ?: air.bearingTo(p.dest) ?: rnd.nextDouble(0.0, 360.0)
        p.cmdAlt = 5000.0; p.cmdHdg = rwy.course; p.cmdIas = 250.0
        // the SID towards where it is going: the one whose end fix lies closest to the exit bearing
        p.sid = air.sids.filter { it.runway == rwy.id }
            .minByOrNull { abs(angleDiff(p.exitBearing, it.legs.last().fix.pos.bearing())) }
        if (!(fromStand && startTaxiOut(p, rwy))) airborne(p, rwy)
        planes += p; markAi(p); spawned++
        return p
    }

    /** A runway for a generated departure, by each runway's published share (any runway in use when none has one). */
    private fun departureRunway(): Runway {
        val use = air.runways.filter { it.departures }.ifEmpty { return air.runways.filter { it.active }.random(rnd) }
        var x = rnd.nextDouble() * use.sumOf { it.departureShare }
        return use.firstOrNull { x -= it.departureShare; x < 0 } ?: use.last()
    }

    /** Into the air off [rwy]: the SID from where it is, and the controller's clock starts. */
    private fun airborne(p: Plane, rwy: Runway) {
        val u = unit(rwy.course)
        p.sid?.let { s ->
            // legs already behind the plane (the climb-out fixes off the runway end) count as flown
            while (p.sidLeg < s.legs.lastIndex && (s.legs[p.sidLeg].fix.pos - p.pos).let { d -> d.x * u.x + d.y * u.y } < 0.5) p.sidLeg++
        }
        p.fsm.process(DepartEvent)
        p.lastAtcAt = simTime; p.lastRequestAt = simTime
        p.viaStar = scenario.autoDescendViaStar
    }

    /** Parks [p] at a free stand with a taxi route to the holding point of [rwy]; false without ground data. */
    private fun startTaxiOut(p: Plane, rwy: Runway): Boolean {
        val g = groundMap ?: return false
        val (hold, along) = g.exits(rwy).firstOrNull() ?: return false
        val term = g.terminalFor(p.callsign)
        val free = g.stands.filter { it.ref !in standsInUse }
        val stand = (free.filter { it.terminal == term }.ifEmpty { free }).randomOrNull(rnd) ?: return false
        val nodes = g.path(stand.node, hold) ?: return false
        standsInUse += stand.ref
        val u = unit(rwy.course)
        p.taxiOut = TaxiOut(rwy, stand, ArrayDeque(nodes.map { g.pos.getValue(it) }), rwy.thr + Vec(u.x * along, u.y * along), simTime + STAND_DWELL_S)
        p.pos = stand.pos; p.alt = rwy.elevationFt.toDouble(); p.ias = 0.0; p.vs = 0.0
        (g.pos.getValue(stand.node) - stand.pos).takeIf { it.len() > 1e-6 }?.let { p.hdg = it.bearing() }
        return true
    }

    /**
     * The tower's take-off clearance: runway free, nobody else lining up or rolling, and the departure off the runway
     * (line-up plus the roll to lift-off, with [RELEASE_MARGIN_S]) before any arrival for it reaches [RUNWAY_CHECK_NM],
     * at that arrival's own groundspeed: a release never makes an arrival go around.
     */
    fun takeoffClear(p: Plane, r: Runway): Boolean {
        if (runwayBusy(r)) return false
        if (planes.any { o -> o !== p && o.taxiOut?.let { it.rwy.id == r.id && (it.stage == TaxiOutStage.LINEUP || it.stage == TaxiOutStage.TAKEOFF) } == true }) return false
        val occupy = (p.taxiOut?.let { (it.lineUp - p.pos).len() / LINEUP_KT * 3600 } ?: 0.0) + rotateKt(p) / ROLL_ACCEL_KT_S + RELEASE_MARGIN_S
        return active().none { o ->
            // inbound to this runway, cleared or expected; one on a downwind (heading away) is not yet a factor
            !o.departure && !o.phase.terminal && (o.fsm.rwy?.id ?: o.expectedRunway) == r.id &&
                (o.phase.onLocaliser || o.phase == Phase.VISUAL || abs(angleDiff(o.hdg, r.course)) < 90) && o.ilsGeometry(r).first.let { along ->
                along > -0.5 && (along - RUNWAY_CHECK_NM).coerceAtLeast(0.0) / max(o.vel.len() * 3600, 60.0) * 3600 < occupy
            }
        }
    }

    private fun rotateKt(p: Plane) = if (p.type.heavy) 160.0 else 145.0

    // ---- coordination with tower ----

    /** Tower coordinates with the player (release requests, gap requests, its messages); off in bare test sims. */
    var towerCoordination = false
    /** "Stop departures": every departure needs an individual release until resumed. */
    var departuresStopped = false
    /** Tower's lines for the game to show and speak: callsign (or null) and text, drained by it. */
    val towerNotes = mutableListOf<Pair<String?, String>>()
    val gapRequests = mutableListOf<GapRequest>()
    private val sidCrossCache = mutableMapOf<String, Boolean>()

    /** The departure's SID crosses the final approach (15 NM out) of another runway arrivals are landing on. */
    fun sidCrossesArrivals(p: Plane, r: Runway): Boolean {
        val sid = p.sid ?: return false
        return sidCrossCache.getOrPut(sid.name) {
            val path = listOf(r.thr) + sid.legs.map { it.fix.pos }
            air.runways.filter { a -> a.id != r.id && a.active && air.stars.any { it.runway == a.id } }.any { a ->
                val far = a.thr + unit(a.course + 180).let { Vec(it.x * 15, it.y * 15) }
                path.zipWithNext().any { (x, y) -> segmentsCross(x, y, a.thr, far) }
            }
        }
    }

    /** Release by the player needed: departures stopped, or a SID across the arrivals. */
    fun needsRelease(p: Plane, r: Runway) = towerCoordination && (departuresStopped || sidCrossesArrivals(p, r))

    /** Nautical miles of gap behind an arrival that let a departure off its runway before the next one is at [RUNWAY_CHECK_NM]. */
    fun gapNeededNm(p: Plane, r: Runway): Int {
        val occupy = (p.taxiOut?.let { (it.lineUp - p.pos).len() / LINEUP_KT * 3600 } ?: 0.0) + rotateKt(p) / ROLL_ACCEL_KT_S + RELEASE_MARGIN_S
        return ceil((RUNWAY_OCCUPANCY_S + occupy) * FINAL_KT / 3600 + RUNWAY_CHECK_NM).toInt()
    }

    /** Inbound arrivals for [r], nearest first, with their distance to the threshold. */
    private fun inboundTo(r: Runway) = active().filter { o ->
        !o.departure && !o.phase.terminal && (o.fsm.rwy?.id ?: o.expectedRunway) == r.id &&
            (o.phase.onLocaliser || o.phase == Phase.VISUAL || abs(angleDiff(o.hdg, r.course)) < 90)
    }.map { it to it.ilsGeometry(r).first }.filter { it.second > -0.5 }.sortedBy { it.second }

    /** Tower's side of a departure holding short: release requests and gap requests. True when it may go. */
    private fun towerTick(p: Plane, r: Runway): Boolean {
        if (!towerCoordination) return true
        val held = !takeoffClear(p, r)
        // a gap behind the next arrival, asked once per departure kept waiting by arrivals (arrivals are the player's)
        if (held && !runwayBusy(r) && gapRequests.none { it.dep == p.callsign } && position == Position.APPROACH) {
            val (lead, _) = inboundTo(r).firstOrNull { !it.first.ai } ?: (null to 0.0)
            if (lead != null && gapRequests.none { it.rwy == r.id && it.after == lead.callsign }) {
                val nm = gapNeededNm(p, r)
                gapRequests += GapRequest(r.id, lead.callsign, nm, p.callsign, simTime)
                towerNotes += p.callsign to "Tower: holding ${p.callsign} short of ${r.id}, request $nm miles behind ${lead.callsign}"
            }
        }
        if (!needsRelease(p, r)) return true
        when (p.release) {
            ReleaseState.RELEASED -> return true
            ReleaseState.NONE -> {
                p.release = ReleaseState.REQUESTED; p.releaseAskedAt = simTime
                val why = if (departuresStopped) "" else ", ${p.sid?.name} crosses the ${r.id} arrivals"
                towerNotes += p.callsign to "Tower: request release ${p.callsign}, runway ${r.id}$why"
            }
            ReleaseState.REQUESTED -> if (simTime - p.releaseAskedAt > RELEASE_ANSWER_S && !p.releasePenalised) {
                p.releasePenalised = true
                award(-1, "unanswered", listOf(p), "release request for ${p.callsign} not answered")
                towerNotes += p.callsign to "Tower: ${p.callsign} still waiting for release, runway ${r.id}"
            }
            ReleaseState.HELD -> if (simTime - p.releaseAskedAt > RELEASE_REASK_S) {
                p.release = ReleaseState.REQUESTED; p.releaseAskedAt = simTime; p.releasePenalised = false
                towerNotes += p.callsign to "Tower: request release ${p.callsign} again, runway ${r.id}"
            }
        }
        return false
    }

    /** The player's answer to tower about one departure: released, or hold. Returns tower's acknowledgement. */
    fun answerRelease(p: Plane, released: Boolean): String {
        val m = p.taxiOut ?: return "Tower: ${p.callsign} is airborne"
        if (released) p.release = ReleaseState.RELEASED
        else { p.release = ReleaseState.HELD; p.releaseAskedAt = simTime; p.releasePenalised = false }
        return if (released) "Tower: ${p.callsign} released, runway ${m.rwy.id}" else "Tower: holding ${p.callsign} at ${m.rwy.id}"
    }

    /** Stop or resume departures, as the player tells tower. */
    fun setDeparturesStopped(stop: Boolean): String {
        departuresStopped = stop
        if (!stop) planes.forEach { if (it.taxiOut != null && it.release != ReleaseState.HELD) it.release = ReleaseState.NONE }
        return if (stop) "Tower: departures stopped, each needs a release" else "Tower: departures resumed"
    }

    /** A gap request is settled when the arrival it is behind lands: the next one far enough back, or not. */
    private fun settleGap(lead: Plane, r: Runway) {
        val g = gapRequests.firstOrNull { it.after == lead.callsign && it.rwy == r.id } ?: return
        gapRequests -= g
        val next = inboundTo(r).firstOrNull { it.first !== lead }
        val gap = next?.second
        if (gap == null || gap >= g.nm - 0.5) award(1, "gap", listOf(lead), "gap behind ${lead.callsign} for ${g.dep}" + (gap?.let { " (%.1f NM)".fmt(it) } ?: ""))
        else award(-1, "gap", listOf(next.first), "no gap behind ${lead.callsign} for ${g.dep} (%.1f NM of ${g.nm})".fmt(gap))
    }

    /** Stand, taxi out at 18 kt (8 in turns) behind traffic, hold short, line up at 10 kt, roll at 4 kt/s, lift off. */
    private fun taxiOutTick(p: Plane, m: TaxiOut, dt: Double, ev: MutableList<Event>) {
        val u = unit(m.rwy.course)
        when (m.stage) {
            TaxiOutStage.STAND -> if (simTime >= m.readyAt) { m.stage = TaxiOutStage.TAXI_OUT; standsInUse -= m.stand.ref }
            TaxiOutStage.TAXI_OUT -> {
                val target = m.path.firstOrNull()
                if (target == null) { m.stage = TaxiOutStage.HOLDING; m.holdingSince = simTime; p.ias = 0.0; return }
                val d = target - p.pos
                val brg = if (d.len() > 1e-6) d.bearing() else p.hdg
                val next = m.path.getOrNull(1)
                val turn = next?.let { abs(((it - target).bearing() - brg + 540) % 360 - 180) } ?: 0.0
                val spd = if (taxiBlocked(p, brg)) 0.0 else if (turn > 40 && d.len() < 0.05) 8.0 else 18.0
                p.ias = spd; if (d.len() > 1e-4) p.hdg = brg
                val step = spd / 3600 * dt
                if (d.len() <= step) { p.pos = target; m.path.removeFirst() } else p.pos = p.pos + Vec(d.x / d.len() * step, d.y / d.len() * step)
            }
            TaxiOutStage.HOLDING -> if (towerTick(p, m.rwy) && takeoffClear(p, m.rwy)) { m.stage = TaxiOutStage.LINEUP; runwayBusyUntil[m.rwy.id] = Double.MAX_VALUE }
            TaxiOutStage.LINEUP -> {
                val d = m.lineUp - p.pos
                val step = LINEUP_KT / 3600 * dt
                p.ias = LINEUP_KT
                if (d.len() <= step) { p.pos = m.lineUp; p.hdg = m.rwy.course; p.ias = 0.0; m.stage = TaxiOutStage.TAKEOFF }
                else { p.hdg = d.bearing(); p.pos = p.pos + Vec(d.x / d.len() * step, d.y / d.len() * step) }
            }
            TaxiOutStage.TAKEOFF -> {
                p.ias += ROLL_ACCEL_KT_S * dt
                val step = p.ias / 3600 * dt
                p.pos = p.pos + Vec(u.x * step, u.y * step)
                if (p.ias >= rotateKt(p)) {
                    p.taxiOut = null
                    p.alt = m.rwy.elevationFt + 35.0; p.vel = Vec(u.x * p.ias / 3600, u.y * p.ias / 3600)
                    runwayBusyUntil[m.rwy.id] = simTime
                    airborne(p, m.rwy)
                    ev += Event.Spawned(p, "")
                }
            }
        }
    }

    /**
     * Something within ~150 m ahead to wait behind: a parked arrival for an arrival; for either, an arrival taxiing or
     * a departure taxiing or holding the same way (head-on traffic passes, so no two aircraft ever wait for each other).
     */
    private fun taxiBlocked(p: Plane, brg: Double) = planes.any { o ->
        o !== p && (o.pos - p.pos).let { v -> v.len() < 0.081 && v.len() > 1e-6 && abs(((v.bearing() - brg + 540) % 360) - 180) < 45 } && run {
            val sameWay = abs(angleDiff(o.hdg, brg)) < 90
            val g = o.ground?.stage
            (p.taxiOut == null && g == GroundStage.PARKED) ||
                (g == GroundStage.TAXI_IN && sameWay) ||
                (o.taxiOut?.stage.let { it == TaxiOutStage.TAXI_OUT || it == TaxiOutStage.HOLDING } && sameWay)
        }
    }

    /** Spawns a real arrival; unknown aircraft types fly with the performance of a known one of the same wake class. */
    fun spawnReal(e: TimetableEntry): Plane? {
        val star = air.stars.firstOrNull { it.entry.name == e.entryFix } ?: air.stars.first()
        val icao = e.callsign.takeWhile { it.isLetter() }
        val airline = air.def.airlines.firstOrNull { it.icao == icao }
        val heavy = Regex("A33|A34|A35|A38|B74|B77|B78|B76|IL96|A30").containsMatchIn(e.type)
        val perf = air.types[e.type] ?: air.types.values.first { it.heavy == heavy }
        val type = if (perf.code == e.type) perf else perf.copy(code = e.type)
        // telephony: the airline's if we know it, else the ICAO letters spelled out
        val telephony = airline?.telephony ?: icao.map { phonetic(it) }.joinToString(" ")
        if (planes.any { it.callsign == e.callsign && !it.phase.terminal }) return null
        val next = star.legs.getOrNull(1)?.fix ?: star.entry
        val p = Plane(e.callsign, telephony, type, star.entry.pos, (rnd.nextInt(12, 18) * 1000).toDouble(),
            (next.pos - star.entry.pos).bearing(), 280.0, star, e.origin)
        p.lastAtcAt = simTime; p.lastRequestAt = simTime
        planes += p; markAi(p); spawned++
        return p
    }
    /**
     * Spawns real arrivals as they cross the sector edge (and, on the first snapshot, those already well inside it),
     * at their real position, level, speed and track; real departures when departures are on. Returns false when
     * the feed is down, so the generated flow takes over.
     */
    private fun liveTick(ev: MutableList<Event>): Boolean {
        val snap = live?.snapshot()
        if (snap == null) { liveStatus = "feed down: generated traffic"; return false }
        liveStatus = "ok"
        live.metar()?.takeIf { it.raw != metarRaw }?.let { applyMetar(it) }
        for (a in snap.aircraft) {
            if (a.hex in liveSpawned) continue
            val d = liveTraffic.distNm(a)
            val prev = liveSeen.put(a.hex, d)
            if (departures && liveTraffic.isDeparture(a)) {
                liveSpawned += a.hex
                spawnDeparture(a.callsign.ifEmpty { null }, a.type, exit = a.track)?.let { ev += Event.Spawned(it, "") }
                continue
            }
            if (!liveTraffic.isArrival(a, live.routeEndpoints(a.callsign)) || active().size >= scenario.maxTraffic) continue
            val crossing = prev != null && prev > SECTOR_NM && d <= SECTOR_NM
            val initial = liveFirst && d <= SECTOR_NM && d > 40
            if (!crossing && !initial) continue
            liveSpawned += a.hex
            spawnLive(a)?.let { ev += Event.Spawned(it, it.fsm.star.entry.name) }
        }
        liveFirst = false
        return true
    }

    /**
     * A real METAR: wind, gust, QNH, visibility and ceiling as reported; thunderstorms seed convective cells (at the
     * field for TS, 10-25 NM out for VCTS or CB/TCU) unless enough are already there.
     */
    fun applyMetar(m: Metar) {
        val first = metarRaw == null
        metarRaw = m.raw
        m.windFrom?.let { windFrom = it }; windKt = m.windKt; windDrifts = false; qnhOverride = m.qnh
        metarGustKt = m.gustKt
        baseVisibilityM = m.visM ?: 9999
        baseCeilingFt = m.ceilingFt ?: 9999
        if (m.thunder || m.vicinity) ensureWeather().seedConvection(near = m.thunder, count = if (m.thunder) 2 else 1)
        // the direction is fixed for the session: say so when the real wind favours the other one
        if (first && m.windFrom != null && m.windKt >= 5 && air.windFavoursOther(m.windFrom) != otherFlow) metarNote = "Real wind ${m.raw.substringAfter(' ').substringAfter(' ').substringBefore(' ')} favours runways ${air.flowName(!otherFlow)}; the session keeps the runways it opened with"
        else if (!first) systemNotes += "New METAR: ${m.raw}"
    }
    private var metarGustKt: Double? = null
    var qnhOverride: Int? = null
    var metarNote: String? = null

    /** A real arrival at its real state; it flies direct to the nearest STAR entry, then the STAR. */
    fun spawnLive(a: LiveAc): Plane? {
        val pos = liveTraffic.pos(a)
        val star = air.stars.minBy { (it.entry.pos - pos).len() }
        val cs = a.callsign.ifEmpty { a.reg?.replace("-", "") ?: a.hex.uppercase() }
        val code = a.type ?: "A320"
        val icao = cs.takeWhile { it.isLetter() }
        val airline = air.def.airlines.firstOrNull { it.icao == icao && cs.length > icao.length }
        val heavy = Regex("A33|A34|A35|A38|B74|B77|B78|B76|IL96|A30").containsMatchIn(code)
        val perf = air.types[code] ?: air.types.values.first { it.heavy == heavy }
        val type = if (perf.code == code) perf else perf.copy(code = code)
        if (planes.any { it.callsign == cs && !it.phase.terminal }) return null
        val alt = a.altFt ?: return null
        // IAS from ground speed: TAS grows ~2% per 1000 ft
        val ias = (a.gsKt / (1 + alt / 1000 * 0.02)).coerceIn(type.vmin.toDouble(), 320.0)
        val p = Plane(cs, airline?.telephony ?: if (airline == null && a.callsign.isEmpty()) cs.map { phonetic(it) }.joinToString(" ") else icao.map { phonetic(it) }.joinToString(" "),
            type, pos, alt, a.track, ias, star, live?.routeOrigin(a.callsign).orEmpty())
        p.cmdIas = ias; p.cmdAlt = alt
        p.lastAtcAt = simTime; p.lastRequestAt = simTime
        planes += p; markAi(p); spawned++
        return p
    }

    val groundMap: Ground? get() = Ground.shared(air)
    private val standsInUse = mutableSetOf<String>()

    /** Plans the rollout, exit, taxi route and stand; false if there is no ground data (fixed occupancy then). */
    fun startGround(p: Plane, r: Runway): Boolean {
        val g = groundMap ?: return false
        val term = g.terminalFor(p.callsign)
        val free = g.stands.filter { it.ref !in standsInUse }
        val stand = (free.filter { it.terminal == term }.ifEmpty { free }).randomOrNull(rnd) ?: return false
        val (along, nodes) = g.arrivalRoute(r, if (p.type.heavy) 1.25 else 0.9, stand.node) ?: return false
        standsInUse += stand.ref
        p.ground = GroundMove(p.fsm, r, along, ArrayDeque(nodes.map { g.pos.getValue(it) } + stand.pos), stand, g.exitAngle(r, nodes) <= RAPID_EXIT_DEG)
        p.fsm.process(TouchdownEvent)
        p.pos = r.thr + unit(r.course).let { Vec(it.x * 0.2, it.y * 0.2) }; p.hdg = r.course; p.alt = r.elevationFt.toDouble()
        return true
    }

    /** Rollout at ~2 kt/s down to the exit's speed, then the taxi route at 18 kt (8 in turns), holding behind traffic. */
    private fun groundTick(p: Plane, m: GroundMove, dt: Double) {
        when (m.stage) {
            GroundStage.ROLLOUT -> {
                val u = unit(m.rwy.course)
                val along = (p.pos - m.rwy.thr).let { it.x * u.x + it.y * u.y }
                val toGo = m.exitAlong - along
                // brake to arrive at the exit at its speed: v² = exit² + 2·a·s, a in kt/h
                val exitKt = if (m.rapidExit) RAPID_EXIT_KT else EXIT_KT
                p.ias = maxOf(exitKt, minOf(maxOf(p.ias - BRAKE_KT_S * dt, minOf(p.ias, ROLLOUT_COAST_KT)), sqrt(exitKt * exitKt + 2 * BRAKE_KT_S * 3600 * maxOf(0.0, toGo))))
                val step = p.ias / 3600 * dt
                if (toGo <= step) { p.pos = m.rwy.thr + Vec(u.x * m.exitAlong, u.y * m.exitAlong); p.fsm.process(ExitReachedEvent); m.path.removeFirstOrNull() }
                else p.pos = p.pos + Vec(u.x * step, u.y * step)
            }
            GroundStage.TAXI_IN -> {
                val target = m.path.firstOrNull()
                if (target == null) { p.fsm.process(AtStandEvent); m.parkedAt = simTime; p.ias = 0.0; return }
                val d = target - p.pos
                val brg = d.bearing()
                val next = m.path.getOrNull(1)
                val turn = next?.let { abs(((it - target).bearing() - brg + 540) % 360 - 180) } ?: 0.0
                var spd = when {
                    turn > 40 && d.len() < 0.05 -> 8.0
                    m.vacated -> maxOf(TAXI_KT, p.ias - BRAKE_KT_S * dt)
                    m.rapidExit -> RAPID_EXIT_KT
                    else -> TAXI_KT
                }
                // hold behind another taxiing aircraft within ~150 m ahead, but never while still on the runway
                if (m.vacated && taxiBlocked(p, brg)) spd = 0.0
                p.ias = spd; if (d.len() > 1e-4) p.hdg = brg
                // along the route, past as many of its closely spaced points as the step covers
                var step = spd / 3600 * dt
                while (step > 0) {
                    val to = m.path.firstOrNull() ?: break
                    val v = to - p.pos; val len = v.len()
                    if (len <= step) { p.pos = to; m.path.removeFirst(); step -= len }
                    else { p.pos = p.pos + Vec(v.x / len * step, v.y / len * step); step = 0.0 }
                }
                // clear of the runway: the occupancy ends
                if (!m.vacated) {
                    val u = unit(m.rwy.course); val v = p.pos - m.rwy.thr
                    if (abs(v.x * u.y - v.y * u.x) > 0.05) { m.vacated = true; runwayBusyUntil[m.rwy.id] = simTime }
                }
            }
            GroundStage.PARKED -> if (simTime - m.parkedAt > 120) { p.fsm.process(ShutdownEvent); standsInUse -= m.stand.ref }
            GroundStage.GONE, GroundStage.AIRBORNE -> {}
        }
    }

    /** Track miles left along the STAR, through its remaining fixes; null off the STAR. */
    private fun starToGo(o: Plane): Double? {
        if (o.phase != Phase.ON_STAR) return null
        val legs = o.fsm.star.legs
        val i = o.fsm.leg.coerceIn(0, legs.lastIndex)
        var d = (legs[i].fix.pos - o.pos).len()
        for (k in i until legs.lastIndex) d += (legs[k + 1].fix.pos - legs[k].fix.pos).len()
        return d
    }

    /** Roughly how far [o] has to fly to [r]'s threshold: along its STAR and on, or straight in once off it. */
    private fun toThreshold(o: Plane, r: Runway): Double =
        starToGo(o)?.let { it + (o.fsm.star.legs.last().fix.pos - r.thr).len() } ?: (o.pos - r.thr).len()

    /**
     * A crew asks for direct to the end of its STAR only when it pays: it cuts at least 2 track miles, still leaves the
     * distance to descend there on a 3° profile (and is not much farther out than that), and does not jump the sequence:
     * no arrival for the same runway ahead of it would end up within twice the in-trail minimum of it.
     */
    fun directWorthAsking(p: Plane): Boolean {
        val last = p.fsm.star.legs.last()
        val alongStar = starToGo(p) ?: return false
        val direct = (last.fix.pos - p.pos).len()
        val saved = alongStar - direct
        if (saved < 2.0) return false
        val descent = (p.alt - (last.altFt ?: MISSED_APPROACH_ALT.toInt())) / GS_FT_PER_NM
        if (direct < descent || direct > descent * 1.5 + 5) return false
        val r = air.runway(p.expectedRunway) ?: return true
        val now = toThreshold(p, r)
        val after = now - saved
        return active().none { o ->
            o !== p && !o.departure && o.expectedRunway == r.id &&
                toThreshold(o, r).let { ahead -> ahead < now && after - ahead < 2 * max(LATERAL_SEP_NM, wakeSpacing(o.type, p.type)) }
        }
    }

    var pilotCalls = true
    private val emergencyAt = mutableMapOf<String, Double>()

    /** A key drawn by weight (null for none). */
    private fun weighted(w: Map<String, Int>): String? {
        val total = w.values.sum().takeIf { it > 0 } ?: return null
        var k = rnd.nextInt(total)
        for ((key, n) in w) { if (k < n) return key; k -= n }
        return null
    }

    fun spawn(): Plane? {
        if (active().size >= scenario.maxTraffic) return null
        if (scenario.totalArrivals?.let { spawned >= it } == true) return null
        val airline = air.def.airlines.flatMap { a -> List(a.weight) { a } }.random(rnd)
        // where it comes from, by the airline's network; it arrives on the STAR whose entry faces that way
        val origin = weighted(airline.routes)
        val free = air.stars.filter { st -> active().none { (it.pos - st.entry.pos).len() < 8 } }
        val star = (origin?.let { o -> air.bearingTo(o) }?.let { b ->
            val toward = air.starsToward(b)
            // the best-placed entry always counts, however far round it lies
            toward.filterIndexed { i, st -> i == 0 || abs(angleDiff(b, st.entry.pos.bearing())) <= ORIGIN_STAR_MAX_DEG }.firstOrNull { it in free }
                ?: return null   // its entry is busy: it comes a little later
        } ?: free.randomOrNull(rnd)) ?: return null
        // heavy share from the scenario, within what the airline flies when it can
        val wantHeavy = rnd.nextDouble() < scenario.heavyShare
        val type = airline.types.map { air.types.getValue(it) }.filter { it.heavy == wantHeavy }.randomOrNull(rnd)
            ?: air.types.values.filter { it.heavy == wantHeavy }.randomOrNull(rnd) ?: air.types.getValue(airline.types.random(rnd))
        var cs: String
        cs = newCallsign(airline)
        val alt = (rnd.nextInt(12, 18) * 1000).toDouble()
        val next = star.legs.getOrNull(1)?.fix ?: star.entry
        val p = Plane(cs, airline.telephony, type, star.entry.pos, alt, (next.pos - star.entry.pos).bearing(), 280.0, star,
            origin.orEmpty())
        p.lastAtcAt = simTime; p.lastRequestAt = simTime
        val forced = !guaranteedEmergencyDone && scenario.guaranteedEmergencyAtS?.let { simTime >= it } == true
        if (forced || rnd.nextDouble() < scenario.emergencyRate) {
            if (forced) guaranteedEmergencyDone = true
            p.emergency = if (rnd.nextBoolean()) Emergency.FUEL else Emergency.MEDICAL
            emergencyAt[cs] = simTime + rnd.nextInt(60, 181)
        }
        planes += p; markAi(p)
        spawned++
        p.viaStar = scenario.autoDescendViaStar
        return p
    }

    // ---- pilot-initiated calls ----

    /** Readbacks vary their wording the way crews do; off in tests for exact phrases. */
    var variedReadbacks = false
    private var lastOptionalCall = -1e9

    fun initialCall(p: Plane, info: String): String {
        p.fsm.process(InitialCallEvent)
        if (p.departure) return "${air.def.departureCall}, ${Phrase.callsign(p)}, passing ${Phrase.level(p.alt)}, climbing ${Phrase.level(p.cmdAlt)}" +
            (p.sid?.let { ", ${Phrase.procedure(it.name)} departure" } ?: "")
        val star = p.fsm.star.name
        val starSpoken = "${star.substringBefore(' ')} ${Phrase.digits(star.substringAfter(' '))} ${phonetic(star.last())}"
        // crews sometimes say where they come from
        val city = air.airport(p.origin)?.city
        val from = if (city != null && (!variedReadbacks || rnd.nextBoolean())) ", inbound from $city" else ""
        return "${air.def.approachCall}, ${Phrase.callsign(p)}, ${Phrase.level(p.alt)}, $starSpoken arrival$from, " +
            "information $info, expecting ILS ${Phrase.runway(p.expectedRunway)}"
    }

    /** At most one pilot call per plane per tick, chosen by fixed priority. */
    private fun pilotCall(p: Plane): String? {
        if (!pilotCalls) return null
        val cs = Phrase.callsign(p)
        val ph = p.phase
        emergencyAt[p.callsign]?.let { at ->
            if (simTime >= at) {
                emergencyAt.remove(p.callsign)
                val e = p.emergency!!
                val what = if (e == Emergency.FUEL) "minimum fuel, fuel endurance two zero minutes, request priority landing"
                    else "medical emergency on board, passenger unconscious, request priority landing"
                return "${e.call}, ${air.def.approachCall}, $cs, $what"
            }
        }
        if (p.altAssigned && !p.levelReported && abs(p.alt - p.cmdAlt) < 50 && ph !in setOf(Phase.TCAS_RA, Phase.GO_AROUND)) {
            p.levelReported = true
            return "$cs, maintaining ${Phrase.level(p.cmdAlt)}"
        }
        if (ph == Phase.ON_GLIDESLOPE && !p.runwayInSight && p.fsm.rwy?.let { p.ilsGeometry(it).first < 8 } == true) {
            p.runwayInSight = true
            return "$cs, runway in sight"
        }
        p.atisReportAt?.let { at ->
            if (simTime >= at) { p.atisReportAt = null; p.lastRequestAt = simTime; return "$cs, we have information $atis" }
        }
        if (p.fieldReportDue && !p.fieldInSight && fieldVisible(p)) {
            p.fieldReportDue = false; p.fieldInSight = true; p.lastRequestAt = simTime
            return "$cs, field in sight"
        }
        if (p.wantsRouting) { p.wantsRouting = false; p.lastRequestAt = simTime; return "$cs, request further routing" }
        val idle = simTime - maxOf(p.lastAtcAt, p.lastRequestAt)
        if (ph == Phase.ON_STAR && simTime - lastOptionalCall >= OPTIONAL_GAP_S && simTime >= p.requestBlockedUntil && !p.askedDirect && !p.fsm.lastLeg && idle > 45 && rnd.nextDouble() < 0.01 * scenario.pilotInitiative && directWorthAsking(p)) {
            p.askedDirect = true; p.lastRequestAt = simTime; lastOptionalCall = simTime
            return "$cs, request direct ${p.fsm.star.legs.last().fix.name}"
        }
        // the optional calls below share one slot every OPTIONAL_GAP_S across the frequency, so a busy hour stays workable
        val slotFree = simTime - lastOptionalCall >= OPTIONAL_GAP_S && simTime >= p.requestBlockedUntil
        fun optional(text: String): String { lastOptionalCall = simTime; p.lastRequestAt = simTime; return text }
        if (slotFree && !p.rideReported && p.alt in 8000.0..26000.0 && rnd.nextDouble() < RIDE_REPORT_P) {
            p.rideReported = true
            val (what, at) = listOf("light chop", "light turbulence", "moderate turbulence").random(rnd) to Phrase.level((p.alt / 1000).roundToInt() * 1000.0)
            return optional("$cs, for information, $what at $at")
        }
        if (p.departure) {
            // level at its cleared level for a while: one request per level, worded as crews do
            if (abs(p.alt - p.cmdAlt) >= 50) p.levelSince = simTime
            if (slotFree && p.cmdAlt < 20000 && simTime - p.levelSince > LEVEL_BEFORE_REQUEST_S && idle > 60 && p.askedHigherAt != p.cmdAlt) {
                p.askedHigherAt = p.cmdAlt
                return optional("$cs, " + when (rnd.nextInt(3)) {
                    0 -> "maintaining ${Phrase.level(p.cmdAlt)}, request higher"
                    1 -> "request further climb"
                    else -> "request climb ${Phrase.level(listOf(24000.0, 28000.0, 32000.0, 36000.0).random(rnd))}"
                })
            }
            return null
        }
        if (slotFree && ph == Phase.ON_STAR && !p.askedHighSpeed && p.alt > 15000 && !p.speedAssigned && rnd.nextDouble() < HIGH_SPEED_P) {
            p.askedHighSpeed = true
            return optional("$cs, request high speed")
        }
        if (p.orbitComplete) { p.orbitComplete = false; p.lastRequestAt = simTime; return "$cs, orbit complete" }
        if (p.clearOfWeather) {
            p.clearOfWeather = false; p.lastRequestAt = simTime
            return "$cs, clear of weather" + (p.devResumeFix?.let { ", request direct ${spokenFix(it.name)}" } ?: ", request vectors")
        }
        if (!p.askedDeviation && mayDeviate(p)) {
            weatherAhead(p)?.let { (deg, dir) ->
                p.askedDeviation = true; p.lastRequestAt = simTime; p.devRequest = deg to dir
                return "$cs, request deviation ${Phrase.digits(deg.toString())} degrees ${if (dir == 'L') "left" else "right"} of track due weather"
            }
        }
        // on the STAR without a descent clearance: ask near the top of descent (3° path to the next lower constraint)
        if (ph == Phase.ON_STAR && !p.viaStar && !p.altAssigned && !p.askedDescent && !p.departure && idle >= DESCENT_REQUEST_IDLE_S) {
            val legs = p.fsm.star.legs.drop(p.fsm.leg)
            val k = legs.indexOfFirst { (it.altFt ?: Int.MAX_VALUE) < p.alt - 500 }
            if (k >= 0) {
                var d = (legs[0].fix.pos - p.pos).len()
                for (j in 1..k) d += (legs[j].fix.pos - legs[j - 1].fix.pos).len()
                if (d < (p.alt - legs[k].altFt!!) / 318.0 + 8) { p.askedDescent = true; p.lastRequestAt = simTime; return "$cs, request descent" }
            }
        }
        if (ph in setOf(Phase.VECTORED, Phase.DIRECT) && !p.askedDescent && p.alt > 10000 && p.pos.len() < 35 && abs(p.vs) < 100 && wantsLower(p)) {
            p.askedDescent = true; p.lastRequestAt = simTime
            return "$cs, approaching top of descent, request " + (if (rnd.nextBoolean()) "descent" else "lower")
        }
        // no requests during a go-around: the next call is "missed approach completed, request vectors"
        if (scenario.pilotInitiative > 0 && ph in setOf(Phase.VECTORED, Phase.DIRECT) && idle > IDLE_CALL_S / scenario.pilotInitiative &&
            simTime - lastOptionalCall >= OPTIONAL_GAP_S && simTime >= p.requestBlockedUntil) {
            lastOptionalCall = simTime
            p.lastRequestAt = simTime
            val rw = Phrase.runway(p.expectedRunway)
            return if (p.alt > 5000) {
                if (!wantsLower(p)) return null
                "Approach, $cs, " + (if (rnd.nextBoolean()) "request further descent" else "request lower")
            } else if (p.pos.len() > ILS_REQUEST_NM) return null
                else "Approach, $cs, " + (listOf("request vectors for the ILS", "request ILS approach $rw") +
                    listOfNotNull("field in sight, request visual approach $rw".takeIf { fieldVisible(p) })).random(rnd)
                    .also { if (it.startsWith("field")) p.fieldInSight = true }
        }
        return null
    }

    /** Pilot has a reason to ask for lower: no descent already cleared/in progress, and above a 3° path (+1000 ft) to the field. */
    private fun wantsLower(p: Plane): Boolean =
        !p.viaStar && p.cmdAlt >= p.alt - 300 && p.vs > -300 && p.alt > p.pos.len() * 318 + 1000

    fun tick(dt: Double): List<Event> {
        val ev = mutableListOf<Event>()
        simTime += dt
        driftWind(dt)
        driftWeather(dt)
        if (departures) {
            if (scenario.departures.isNotEmpty() && (timed || depNext < scenario.departures.size)) {
                val lead = if (groundMap != null) TAXI_OUT_LEAD_S else 0.0
                while (depNext < scenario.departures.size && simTime >= scenario.departures[depNext].atS - lead) {
                    val d = scenario.departures[depNext++]
                    spawnDeparture(d.callsign, d.type, d.runway, d.exitBearing, fromStand = true)?.let { if (it.taxiOut == null) ev += Event.Spawned(it, "") }
                }
            } else if (simTime >= nextDeparture && planes.count { it.departure && it.taxiOut != null } + active().count { it.departure } < scenario.maxDepartures) {
                spawnDeparture(fromStand = true)?.let { if (it.taxiOut == null) ev += Event.Spawned(it, "") }
                // after a replayed list (untimed): on at the list's own average rate
                val interval = averageGap(scenario.departures.map { it.atS }) ?: scenario.departureIntervalAt(simTime)
                nextDeparture = simTime + interval * (1 + 0.3 * (rnd.nextDouble() * 2 - 1))
            }
        }
        // a real timetable replaces the generated flow
        if (timetable.isNotEmpty() && (timed || timetableNext < timetable.size)) {
            while (timetableNext < timetable.size && simTime >= timetable[timetableNext].atS) {
                spawnReal(timetable[timetableNext++])?.let { ev += Event.Spawned(it, it.fsm.star.entry.name) }
            }
            nextSpawn = if (timed || timetableNext < timetable.size) Double.MAX_VALUE else simTime + (averageGap(timetable.map { it.atS }) ?: 120.0)
            if (timed && timetableNext >= timetable.size && active().isEmpty() && finished == null && spawned > 0) finished = "All arrivals handled"
        }
        val feedUp = isLive && liveTick(ev)
        if (feedUp) nextSpawn = simTime + 60
        if (simTime >= nextWave) { waveLeft += scenario.waveSize; nextWave += scenario.wavePeriodS }
        if (simTime >= nextSpawn) {
            spawn()?.let { ev += Event.Spawned(it, air.fixes.minBy { f -> (f.pos - it.pos).len() }.name) }
            nextSpawn = if (waveLeft > 0) { waveLeft--; simTime + 25 }
                else simTime + (averageGap(timetable.map { it.atS }) ?: scenario.intervalAt(simTime)) * (1 + scenario.spawnJitter * (rnd.nextDouble() * 2 - 1))
        }
        if (timed) scenario.timeLimitMin?.let { if (simTime >= it * 60 && finished == null) finished = "Time is up" }
        if (timed) scenario.totalArrivals?.let { if (spawned >= it && active().isEmpty() && finished == null) finished = "All arrivals handled" }
        scenario.failScore?.let { if (score < it && gameOver == null) gameOver = "Score below $it" }
        for (p in active()) if (!p.viaStarInit) p.fsm.process(VerticalInitEvent(scenario.autoDescendViaStar && !p.departure))
        for (p in active()) { p.fsm.process(RequestClockEvent(simTime)); if (p.ai) aiControl(p) }
        for (p in active()) fly(p, dt)
        for (p in planes) p.ground?.let { if (it.stage != GroundStage.GONE) groundTick(p, it, dt) }
        for (p in planes.filter { it.taxiOut != null }) taxiOutTick(p, p.taxiOut!!, dt, ev)
        val collided = detectCollisions(ev)
        val ra = tcasAdvisories()
        val wakeGa = checkWake(ev)
        for (p in active()) {
            val before = p.phase
            p.fsm.process(Sensed(sense(p, p.callsign in collided, ra, p.callsign in wakeGa)))
            // chained direct: at the fix, on to the next one; the last one, if on the STAR, rejoins it
            if (before == Phase.DIRECT && p.phase == Phase.VECTORED && p.route.isNotEmpty()) {
                val next = p.route.removeFirst()
                val leg = p.fsm.star.legs.indexOfFirst { it.fix === next }
                if (p.route.isEmpty() && leg >= 0) p.fsm.process(ResumeStarEvent(leg))
                else p.fsm.process(DirectEvent(next))
            } else if (before == Phase.DIRECT && p.phase == Phase.VECTORED) p.wantsRouting = true
            if (before == Phase.DEVIATING && p.phase == Phase.VECTORED) p.clearOfWeather = true
            selfDeviate(p)?.let { ev += it }
            if (before == Phase.ORBITING && p.phase == p.fsm.beforeOrbit) { p.orbitComplete = true; if (p.phase == Phase.VECTORED) p.turnDir = null }
            // reaching the fix, the missed-approach altitude or clear of conflict: hold the present heading
            if (p.phase == Phase.VECTORED && before != Phase.VECTORED) { p.cmdHdg = p.hdg; p.turnDir = null }
            // end of the STAR with an approach clearance: turn onto the localiser course
            entered(p, before)?.let { ev += it }
            // after it, so entered() leaving the STAR can't undo the approach descent
            if (p.phase == Phase.CLEARED && (before == Phase.ON_STAR || before == Phase.APPROACH_TRANSITION)) {
                val r = p.fsm.rwy!!
                p.cmdHdg = r.course; p.ownIntercept = true
                if (!p.altAssigned) p.cmdAlt = min(p.alt, interceptAlt(r))
            }
            // cleared for the ILS on a vector that never meets the localiser: the crew asks for a heading instead of flying on
            if ((p.phase == Phase.CLEARED || p.phase == Phase.INTERCEPTING) && !p.ownIntercept && !p.noInterceptCalled && pilotCalls && !p.ai) {
                val r = p.fsm.rwy
                if (r != null && abs(angleDiff(p.hdg, p.cmdHdg)) < 5 && !headingMeetsLocaliser(p, r)) {
                    p.noInterceptCalled = true
                    ev += Event.PilotCall(p, "${Phrase.callsign(p)}, ${Phrase.heading(p.cmdHdg)} doesn't intercept the localiser ${Phrase.runway(r.id)}, request vectors")
                }
            }
            // clearance limit reached without an approach clearance: hold as published, and say so
            if (before == Phase.ON_STAR && p.phase == Phase.HOLDING && pilotCalls && !p.ai)
                ev += Event.PilotCall(p, "${Phrase.callsign(p)}, holding at ${p.fsm.holdFix!!.name}, ${Phrase.level(p.alt)}")
            if (!p.phase.terminal && !p.ai) pilotCall(p)?.let {
                ev += Event.PilotCall(p, it); p.pendingReportAt = simTime
                if ("request" in it) p.fsm.process(RequestMadeEvent(it))
            }
            p.pendingReportAt?.let { at ->
                if (simTime - at > 60 && !p.phase.terminal) {
                    p.fsm.process(ReportLapsedEvent)
                    if (scenario.unackedReportPenalty > 0) award(-scenario.unackedReportPenalty, "unanswered", listOf(p), "${p.callsign} call not answered for 60 s")
                }
            }
        }
        checkSeparation(ev)
        return ev
    }

    // ---- wind ----

    /** Slow random walk of the session wind. */
    var windDrifts = true

    // ---- weather ----

    /** Thunderstorm cells, evolving through the scenario's weather pattern (see [WeatherSystem]). */
    val weather: MutableList<WeatherCell> get() = wxSystem?.cells ?: fixedCells
    private val fixedCells = mutableListOf<WeatherCell>()
    var weatherEnabled = true
    /** Created on the first tick with weather on, from its own random stream: traffic stays the same with it off. */
    var wxSystem: WeatherSystem? = null; private set

    private fun driftWeather(dt: Double) {
        if (!weatherEnabled) return
        ensureWeather().tick(dt, windFrom, windKt)
    }

    private fun ensureWeather(): WeatherSystem = wxSystem ?: WeatherSystem(Random(rnd.nextLong()),
        scenario.weatherPattern.ifEmpty { WeatherSystem.legacy(scenario.weatherCells, scenario.weatherLine) }, SECTOR_NM)
        .also { it.cells += fixedCells; wxSystem = it }

    /**
     * Whether the crew may ask for, or start, a weather deviation. Not in the final stages of an approach: cleared for
     * one and near the runway, the turn onto the localiser is coming, so the current heading is not the track to check;
     * and never low, on final or climbing away from a go-around, whatever lateral clearance it has by then. Dangerous
     * weather on short final means a go-around ([windshear]), not a way round the cell.
     */
    private fun mayDeviate(p: Plane) = p.phase in setOf(Phase.ON_STAR, Phase.VECTORED, Phase.DIRECT) &&
        p.alt > MIN_DEVIATION_ALT && p.fsm.rwy.let { it == null || (it.thr - p.pos).len() > APPROACH_NO_DEVIATION_NM }

    /**
     * A heavy or extreme core about a minute and a half ahead with no deviation approved: the crew won't fly into it,
     * turns away on its own and says so (the controller's "unable" or silence doesn't change that).
     */
    private fun selfDeviate(p: Plane): Event? {
        if (!mayDeviate(p)) return null
        val (deg, dir) = weatherAhead(p, 1.5) ?: return null
        p.devResumeFix = if (p.phase == Phase.ON_STAR) p.fsm.star.legs[p.fsm.leg].fix else p.fsm.fix ?: p.devResumeFix
        p.devHdg = norm360(p.hdg + if (dir == 'L') -deg.toDouble() else deg.toDouble()); p.devDeg = deg; p.devDir = dir
        if (p.fsm.process(DeviationEvent) != ru.nsk.kstatemachine.statemachine.ProcessingResult.PROCESSED) return null
        p.devStart = simTime; p.devRequest = null; p.route.clear()
        if (p.ai || !pilotCalls) return null
        p.pendingReportAt = simTime
        return Event.PilotCall(p, "${Phrase.callsign(p)}, unable to continue due weather, deviating ${Phrase.digits(deg.toString())} degrees " +
            "${if (dir == 'L') "left" else "right"}, will report clear of weather")
    }

    /** If the plane's next 4 minutes cross a cell: the deviation it would ask for (degrees, side). */
    fun weatherAhead(p: Plane, minutes: Double = 4.0): Pair<Int, Char>? {
        val ahead = p.vel.len() * 60 * minutes
        val u = unit(p.hdg)
        // crews accept light and moderate returns; only the heavy core (and extreme, with a wider berth) is avoided
        for (c in weather) {
            val rh = c.radiusOf(WxLevel.HEAVY).takeIf { it > 0 } ?: continue
            val margin = if (c.radiusOf(WxLevel.EXTREME) > 0) 3.0 else 2.0
            val rel = c.centre - p.pos
            val along = rel.x * u.x + rel.y * u.y
            if (along < 0 || along > ahead + rh) continue
            val cross = rel.x * u.y - rel.y * u.x // > 0: cell right of track
            if (abs(cross) > rh + margin - 0.5) continue
            val need = deg(kotlin.math.atan2(rh + margin - abs(cross), along.coerceAtLeast(1.0)))
            val deg = (((need + 4) / 5).toInt() * 5).coerceIn(10, 40)
            return deg to if (cross > 0) 'L' else 'R'
        }
        return null
    }

    private fun driftWind(dt: Double) {
        windFrom = norm360(windFrom + scenario.windShiftDegPerMin * dt / 60)
        if (windDrifts) {
            windFrom = norm360(windFrom + (rnd.nextDouble() - 0.5) * 0.1 * dt)
            windKt = (windKt + (rnd.nextDouble() - 0.5) * 0.05 * dt).coerceIn(0.0, 30.0)
            // now and then a real shift: 20-45° over a few minutes (a front, a sea breeze setting in)
            if (shiftTo == null && rnd.nextDouble() < dt / WIND_SHIFT_MEAN_S) shiftTo = norm360(windFrom + rnd.nextDouble(20.0, 45.0) * (if (rnd.nextBoolean()) 1 else -1))
            shiftTo?.let { t ->
                val d = angleDiff(windFrom, t)
                if (abs(d) <= 10.0 * dt / 60) { windFrom = t; shiftTo = null } else windFrom = norm360(windFrom + sign(d) * 10.0 * dt / 60)
            }
        }
        windGustKt = gustNow()
        checkAtis()
    }
    private var shiftTo: Double? = null

    /** Gusts: a strong wind is gusty; a cell near the field adds its outflow. Reported (as METAR) only 10 kt above the mean. */
    var windGustKt: Double? = null
    private fun gustNow(): Double? {
        val base = if (windKt >= 15) 8.0 else 0.0
        val outflow = weather.maxOfOrNull { c ->
            val near = (1 - ((c.centre.len() - c.radiusOf(WxLevel.LIGHT)) / 15).coerceIn(0.0, 1.0))
            c.intensity * near * 25
        } ?: 0.0
        val extra = max(max(base, outflow), (metarGustKt ?: 0.0) - windKt)
        return if (extra >= 10) windKt + extra else null
    }

    /** Tailwind on the runways in use (gusts included), knots; negative is a headwind. */
    fun tailwindKt(): Double = -(windGustKt ?: windKt) * cos(rad(windFrom - if (otherFlow) air.otherTrack else air.primaryTrack))
    private var tailwindNoted = false

    // ---- ATIS ----

    /** The current ATIS letter (index into the alphabet). */
    var atisIdx = 0
    val atis: String get() = phonetic('A' + atisIdx)
    /** System lines for the game to show (ATIS changes, tailwind), drained by it. */
    val systemNotes = mutableListOf<String>()

    private data class AtisWx(val windFrom: Double, val windKt: Double, val gust: Double?, val vis: Int, val ceiling: Int, val qnh: Int)
    private var atisWx: AtisWx? = null
    private fun visBand(m: Int) = when { m >= 5000 -> 2; m >= 1500 -> 1; else -> 0 }
    private fun ceilBand(ft: Int) = when { ft >= 1500 -> 2; ft >= 1000 -> 1; else -> 0 }

    /** A significant change (wind 30°+ at 10 kt+, speed or gust 10 kt, visibility or ceiling band, QNH): next letter. */
    private fun checkAtis() {
        val now = AtisWx(windFrom, windKt, windGustKt, fieldVisibilityM(), fieldCeilingFt(), qnh)
        val was = atisWx ?: run { atisWx = now; return }
        val significant = abs(angleDiff(was.windFrom, now.windFrom)) >= 30 && max(was.windKt, now.windKt) >= 10 ||
            abs(was.windKt - now.windKt) >= 10 ||
            (was.gust == null) != (now.gust == null) || was.gust != null && now.gust != null && abs(was.gust - now.gust) >= 10 ||
            visBand(was.vis) != visBand(now.vis) || ceilBand(was.ceiling) != ceilBand(now.ceiling) || was.qnh != now.qnh
        if (significant) {
            atisWx = now
            atisIdx = (atisIdx + 1) % 26
            systemNotes += "ATIS information $atis now current: ${atisText()}"
            // the crews on frequency pick it up and say so, each in its own time
            for (p in active()) if (!p.ai && p.fsm.contacted && !p.phase.onLocaliser) p.atisReportAt = simTime + rnd.nextDouble(20.0, 120.0)
        }
        val tw = tailwindKt()
        if (tw > TAILWIND_LIMIT_KT && !tailwindNoted) {
            tailwindNoted = true
            systemNotes += "Tailwind %.0f kt on runways %s is over the %d kt limit: a change of runway direction would be due (not simulated mid-session)".fmt(tw, air.flowName(otherFlow), TAILWIND_LIMIT_KT.toInt())
        } else if (tw < TAILWIND_LIMIT_KT - 3) tailwindNoted = false
    }

    /** The ATIS weather line: "wind 240 degrees 18 knots gusting 28, visibility 3000 metres, ceiling 1500 feet, QNH 1009". */
    fun atisText(): String {
        val w = "wind %03d degrees %d knots".fmt(windFrom.roundToInt().let { if (it == 0) 360 else it }, windKt.roundToInt()) +
            (windGustKt?.let { " gusting ${it.roundToInt()}" } ?: "")
        val vis = fieldVisibilityM().let { if (it >= 9999) "visibility 10 kilometres or more" else "visibility $it metres" }
        val cb = if (WeatherSystem.levelAt(weather, Vec(0.0, 0.0)) != null || weather.any { it.centre.len() < 15 && it.intensity > WxLevel.HEAVY.threshold }) ", thunderstorm in the vicinity" else ""
        return "$w, $vis, ceiling ${fieldCeilingFt()} feet$cb, QNH $qnh"
    }

    /** Wind velocity in NM/s (blowing towards windFrom + 180). */
    fun windVec(): Vec = unit(windFrom + 180).let { Vec(it.x * windKt / 3600, it.y * windKt / 3600) }

    // ---- collision ----

    private fun detectCollisions(ev: MutableList<Event>): Set<String> {
        val a = active()
        val out = mutableSetOf<String>()
        for (i in a.indices) for (j in i + 1 until a.size) {
            val p = a[i]; val q = a[j]
            if ((p.pos - q.pos).len() < COLLISION_NM && abs(p.alt - q.alt) < COLLISION_FT) {
                out += p.callsign; out += q.callsign
                gameOver = "💥 MID-AIR COLLISION ${p.callsign} / ${q.callsign}"
                ev += Event.Collision(p, q)
            }
        }
        return out
    }

    // ---- TCAS ----

    /**
     * Predicts each pair's closest point of approach over the next [TCAS_LOOKAHEAD_S] seconds; a pair predicted
     * inside [TCAS_NM] / [TCAS_FT] gets coordinated opposite senses: the higher plane climbs, the lower descends.
     * Planes already following an RA keep their sense while the threat lasts. RAs are inhibited below 1100 ft.
     */
    fun tcasAdvisories(): Map<String, Int> {
        val a = active().filter { it.alt > 1100 }
        val sense = mutableMapOf<String, Int>()
        for (i in a.indices) for (j in i + 1 until a.size) {
            val p = a[i]; val q = a[j]
            val rel = q.pos - p.pos
            val relV = q.vel - p.vel
            val v2 = relV.x * relV.x + relV.y * relV.y
            val t = if (v2 < 1e-12) 0.0 else (-(rel.x * relV.x + rel.y * relV.y) / v2).coerceIn(0.0, TCAS_LOOKAHEAD_S)
            val d = Vec(rel.x + relV.x * t, rel.y + relV.y * t).len()
            val dz = (q.alt + q.vs / 60 * t) - (p.alt + p.vs / 60 * t)
            // an RA in progress lasts until the closest point of approach has passed
            val ongoing = (p.phase == Phase.TCAS_RA || q.phase == Phase.TCAS_RA) && t > 0 && d < TCAS_NM
            if (!ongoing && (d >= TCAS_NM || abs(dz) >= TCAS_FT)) continue
            val pUp = when {
                p.phase == Phase.TCAS_RA -> p.fsm.raSense > 0
                q.phase == Phase.TCAS_RA -> q.fsm.raSense < 0
                p.alt != q.alt -> p.alt > q.alt
                else -> p.callsign < q.callsign
            }
            sense.getOrPut(p.callsign) { if (pUp) 1 else -1 }
            sense.getOrPut(q.callsign) { if (pUp) -1 else 1 }
        }
        return sense
    }

    // ---- wake turbulence ----

    /** Required spacing on final behind [leader], in NM. */
    /** Positive points scale with the scenario's difficulty. */
    private fun points(base: Int) = (base * scenario.scoreMultiplier).roundToInt()

    fun wakeSpacing(leader: TypeDef, follower: TypeDef) = when {
        leader.heavy && follower.heavy -> 4.0
        leader.heavy -> 5.0
        else -> 3.0
    }

    /** Penalises each new wake-spacing violation on final; returns followers so close they must go around. */
    private fun checkWake(ev: MutableList<Event>): Set<String> {
        val ga = mutableSetOf<String>()
        val now = mutableSetOf<Pair<String, String>>()
        active().filter { it.phase.onLocaliser && it.fsm.rwy != null }.groupBy { it.fsm.rwy!!.id }.values.forEach { onFinal ->
            val sorted = onFinal.map { it to it.ilsGeometry(it.fsm.rwy!!).first }.sortedBy { it.second }
            for ((lead, follow) in sorted.zipWithNext()) {
                val gap = follow.second - lead.second
                val need = wakeSpacing(lead.first.type, follow.first.type)
                if (gap >= need) continue
                val key = lead.first.callsign to follow.first.callsign
                now += key
                if (key !in wakeConflicts) {
                    award(-3, "wake", listOf(follow.first, lead.first), "wake spacing ${follow.first.callsign} behind ${lead.first.callsign}, %.1f NM / %.0f required".fmt(gap, need))
                    ev += Event.Wake(follow.first, lead.first, gap, need)
                }
                if (gap < need - WAKE_GA_MARGIN_NM && follow.second < 10) ga += follow.first.callsign
            }
        }
        wakeConflicts.retainAll(now); wakeConflicts += now
        return ga
    }

    /** Entry actions + scoring after the machine moved from [prev]. Returns an event if the phase changed. */
    /** The approach's lowest published intercept altitude, or 3000 ft. */
    /** The present heading crosses the extended centreline 2-30 NM out (or the plane is already on it). */
    fun headingMeetsLocaliser(p: Plane, r: Runway): Boolean {
        val (along, xt) = p.ilsGeometry(r)
        if (abs(xt) < 0.3 && along > 0) return true
        val h = unit(p.cmdHdg); val u = unit(r.course)
        val dXt = h.x * u.y - h.y * u.x; val dAlong = -(h.x * u.x + h.y * u.y)
        if (abs(dXt) < 1e-6 || sign(dXt) == sign(xt)) return false
        val at = along + dAlong * (-xt / dXt)
        return at in 2.0..30.0
    }

    private fun interceptAlt(r: Runway): Double =
        air.approach(r.id)?.let { a -> (a.transitions.values.flatten() + a.final).mapNotNull { it.altFt }.minOrNull() }?.toDouble() ?: 3000.0

    /** Which side the player works; the other side is flown by an AI controller when [aiOthers] is on. */
    fun markAi(p: Plane) {
        val other = aiOthers && p.departure != (position == Position.DEPARTURE)
        p.fsm.process(AssignEvent(if (!other) Owner.OURS else if (p.departure) Owner.AI_DEPARTURE else Owner.AI_APPROACH))
    }

    /**
     * The AI controller for the other position. Departures: climb via the SID to FL240, handed off at its end.
     * Arrivals: descend via the STAR, cleared for the ILS once the approach ahead is clear (one aircraft on the
     * transition per runway, the previous one inside 10 NM on the localiser), handed to tower when established;
     * after a missed approach, direct to the STAR's end for another go.
     */
    private fun aiControl(p: Plane) {
        if (p.departure) {
            if (!p.altAssigned) { p.cmdAlt = 24000.0; p.altAssigned = true }
            return
        }
        p.viaStar = true
        val rwy = air.runway(p.fsm.star.runway) ?: return
        val end = p.fsm.star.legs.last().fix
        when {
            p.phase == Phase.ESTABLISHED || p.phase == Phase.ON_GLIDESLOPE -> apply(p, listOf(Cmd.Handoff))
            // after a missed approach (hold at the missed fix, or vectors): back to the STAR's end for another go
            p.phase == Phase.HOLDING && p.fsm.holdFix !== end || p.phase == Phase.VECTORED -> apply(p, listOf(Cmd.Direct(end.name)))
            // already cleared and flying it
            p.fsm.rwy != null && p.phase != Phase.HOLDING && p.phase != Phase.DIRECT -> {}
            (p.phase == Phase.ON_STAR && (end.pos - p.pos).len() < 25 || p.phase == Phase.HOLDING || p.phase == Phase.DIRECT && p.fsm.fix === end) &&
                approachClear(rwy, p) -> apply(p, listOf(Cmd.Ils(rwy.id)))
        }
    }

    /** Visual conditions: no thunderstorm cell near the plane or the field. */
    fun vmc(p: Plane) = fieldVisibilityM() >= 5000 && fieldCeilingFt() >= 1500 &&
        weather.none { (it.centre - p.pos).len() < it.radiusOf(WxLevel.MODERATE) + 3 }

    /** Fair-weather visibility and ceiling (a METAR may set them); a cell over the field brings both down. */
    var baseVisibilityM = 9999
    var baseCeilingFt = 3000
    fun fieldVisibilityM(): Int = min(baseVisibilityM, when (WeatherSystem.levelAt(weather, Vec(0.0, 0.0))) {
        null -> 9999; WxLevel.LIGHT -> 6000; WxLevel.MODERATE -> 3000; WxLevel.HEAVY -> 1500; WxLevel.EXTREME -> 800
    })
    fun fieldCeilingFt(): Int = min(baseCeilingFt, when (WeatherSystem.levelAt(weather, Vec(0.0, 0.0))) {
        null -> 9999; WxLevel.LIGHT -> 2500; WxLevel.MODERATE -> 1500; WxLevel.HEAVY -> 1000; WxLevel.EXTREME -> 600
    })

    /** The crew can see the field: within ~20 NM in visual conditions. */
    fun fieldVisible(p: Plane) = p.pos.len() <= VISUAL_RANGE_NM && vmc(p)

    private fun approachClear(r: Runway, me: Plane): Boolean = active().none { q ->
        q !== me && q.fsm.rwy === r && (q.phase in setOf(Phase.APPROACH_TRANSITION, Phase.CLEARED, Phase.INTERCEPTING, Phase.VISUAL) ||
            q.phase.onLocaliser && q.ilsGeometry(r).first > 10)
    }

    fun entered(p: Plane, prev: Phase): Event? {
        val next = p.phase
        if (prev == next) return null
        // handed to tower, landed or out of the sector: transferred (ignored if already)
        if (next == Phase.HANDED_OFF || next.terminal) p.fsm.process(TransferEvent)
        if (prev == Phase.ON_STAR) {
            if (!p.altAssigned) p.cmdAlt = p.alt
            if (!p.speedAssigned) p.cmdIas = p.ias
        }
        // the other position's traffic: the same flying, none of the scoring
        if (p.ai) {
            when (next) {
                Phase.GO_AROUND -> { p.cmdHdg = p.fsm.rwy?.course ?: p.hdg; p.turnDir = null; p.cmdAlt = MISSED_APPROACH_ALT; p.cmdIas = 200.0 }
                Phase.LANDED -> p.fsm.rwy?.let { r -> runwayBusyUntil[r.id] = if (startGround(p, r)) Double.MAX_VALUE else simTime + RUNWAY_OCCUPANCY_S }
                Phase.COLLIDED -> award(-100, "collision", listOf(p), "${p.callsign} mid-air collision")
                else -> {}
            }
            return Event.Changed(p, prev, next)
        }
        when (next) {
            Phase.GO_AROUND -> {
                p.cmdHdg = p.fsm.rwy?.course ?: p.hdg; p.turnDir = null
                p.cmdAlt = MISSED_APPROACH_ALT; p.cmdIas = 200.0
                gapRequests.removeAll { it.after == p.callsign }
                goArounds++; award(-5, "go_around", listOf(p), "${p.callsign} go-around (${p.fsm.goAroundReason})")
            }
            Phase.HANDED_OFF -> award(points(2), "handoff", listOf(p), "${p.callsign} handed to tower")
            Phase.HOLDING, Phase.ORBITING -> p.stats.delayExcused = trafficAhead(p)
            Phase.LANDED -> {
                p.fsm.rwy?.let { settleGap(p, it) }
                val pts = points((if (prev == Phase.HANDED_OFF) 10 else 5) + (if (p.emergency != null) 5 else 0))
                if (prev != Phase.HANDED_OFF) missingHandoffs++
                // spacing on final: the next arrival on the same localiser
                val rwy = p.fsm.rwy
                val follower = rwy?.let { r -> active().filter { it !== p && it.fsm.rwy === r && it.phase.onLocaliser }.minByOrNull { it.ilsGeometry(r).first } }
                follower?.let { f -> spacing += f.ilsGeometry(rwy).first to wakeSpacing(p.type, f.type) }
                landed++; award(pts, "landed", listOf(p), "${p.callsign} landed ${p.fsm.rwy?.id}" + if (prev == Phase.HANDED_OFF) "" else " (no handoff)")
                arrivalDebrief(p)
                // tight but legal spacing behind it: the follower within a mile of its minimum
                follower?.let { f ->
                    val gap = f.ilsGeometry(rwy).first; val need = max(LATERAL_SEP_NM, wakeSpacing(p.type, f.type))
                    if (!f.ai && gap >= need && gap <= need + 1) award(points(2), "spacing", listOf(f, p), "${f.callsign} %.1f NM behind ${p.callsign} at touchdown (minimum %.0f)".fmt(gap, need))
                }
                p.fsm.rwy?.let { r -> runwayBusyUntil[r.id] = if (startGround(p, r)) Double.MAX_VALUE else simTime + RUNWAY_OCCUPANCY_S }
            }
            Phase.LEFT_SECTOR -> if (p.departure && p.alt >= 10000) {
                departed++; award(points(5), "departed", listOf(p), "${p.callsign} departed")
                if (p.stats.levelOffs == 0) award(points(2), "climb", listOf(p), "${p.callsign} continuous climb")
            } else if (p.departure) award(-5, "left_low", listOf(p), "${p.callsign} left the sector below 10000 ft")
            else award(-10, "left_sector", listOf(p), "${p.callsign} left the sector")
            Phase.TCAS_RA -> note("${p.callsign} TCAS RA ${if (p.fsm.raSense > 0) "climb" else "descend"}")
            Phase.COLLIDED -> award(-100, "collision", listOf(p), "${p.callsign} mid-air collision")
            else -> {}
        }
        return Event.Changed(p, prev, next)
    }

    fun sense(p: Plane, collided: Boolean = false, ra: Map<String, Int> = emptyMap(), wakeGa: Boolean = false): Facts {
        val ph = p.phase
        val base = Facts(
            // a departure at the end of its SID, high enough, is handed to the area controller: out of the sector
            outOfSector = p.pos.len() > SECTOR_NM || p.sidDone,
            now = simTime,
            holdFixReached = ph == Phase.HOLDING && p.fsm.holdFix?.let { (it.pos - p.pos).len() < 1.0 } == true,
            holdOutboundDone = ph == Phase.HOLDING && p.fsm.holdLeg == HoldLeg.OUTBOUND && simTime >= p.fsm.holdOutUntil,
            collided = collided,
            raSense = if (ph == Phase.TCAS_RA) 0 else ra[p.callsign] ?: 0,
            raClear = ph == Phase.TCAS_RA && p.callsign !in ra,
        )
        val fix = when (ph) {
            Phase.ON_STAR -> p.fsm.legFix
            Phase.APPROACH_TRANSITION -> p.fsm.procFix
            else -> p.fsm.fix.takeIf { ph == Phase.DIRECT }
        }
        val rwy = p.fsm.rwy.takeIf { ph in setOf(Phase.CLEARED, Phase.INTERCEPTING, Phase.VISUAL) || ph.onLocaliser }
        if (rwy == null) return base.copy(
            fixReached = fix != null && (fix.pos - p.pos).len() < 1.5,
            missedApproachAltReached = ph == Phase.GO_AROUND && p.alt >= MISSED_APPROACH_ALT - 50,
            orbitDone = ph == Phase.ORBITING && p.orbitCount?.let { p.orbitTurned >= 360.0 * it } == true,
            weatherClear = ph == Phase.DEVIATING && simTime - p.devStart > 60 &&
                (simTime - p.devStart > 180 || weather.none { (it.centre - p.pos).len() < it.radiusOf(WxLevel.HEAVY) + 8 }),
        )
        val (along, xt) = p.ilsGeometry(rwy)
        val gsAlt = rwy.elevationFt + along * GS_FT_PER_NM
        val converging = abs(angleDiff(p.hdg, rwy.course)) < 90 &&
            (xt == 0.0 || sign(angleDiff(rwy.course, p.hdg)) != sign(xt) || abs(xt) < 0.6)
        val atThreshold = ph.onLocaliser && along <= 0.05
        // visual: lined up on a short final, the crew flies on as on the glide path; not lined up by a mile out, it goes around
        if (ph == Phase.VISUAL) return base.copy(
            locCapture = along in 1.5..VISUAL_JOIN_MAX_NM + 1 && abs(xt) < 0.4 && abs(angleDiff(p.hdg, rwy.course)) < 20,
            goAround = when {
                wakeGa -> "wake turbulence"
                along in 0.0..1.5 && abs(xt) < 1.5 && abs(angleDiff(p.hdg, rwy.course)) < 90 -> "not stabilised"
                else -> null
            },
        )
        val goAround = if (!ph.onLocaliser) null else when {
            wakeGa -> "wake turbulence"
            windshear(p, along) -> "windshear"
            along < RUNWAY_CHECK_NM && runwayBusy(rwy) && (along < RUNWAY_LATE_CHECK_NM || !vacating(rwy)) -> "runway occupied"
            ph == Phase.HANDED_OFF && tooCloseBehind(p, rwy, along) -> "too close behind traffic, tower's instruction"
            along < 3 && p.alt > gsAlt + 500 -> "unstable, too high"
            atThreshold && !(p.fsm.onGs && p.alt - rwy.elevationFt < 300) -> "not stabilised"
            else -> null
        }
        return base.copy(
            inInterceptZone = along in 0.5..25.0 && abs(xt) < 4 && converging,
            locCapture = along in 0.5..25.0 && abs(xt) < 0.6 && abs(angleDiff(p.hdg, rwy.course)) < 60,
            gsCapture = p.alt <= gsAlt + 100,
            atThreshold = atThreshold,
            goAround = goAround,
        )
    }

    /**
     * Heavy rain / a downburst on short final: now and then the crew gets a windshear warning and goes around. The chance is
     * per approach (drawn once for each level the aircraft meets, not every tick), and after one such go-around there is no
     * other for [WINDSHEAR_GAP_S], so a cell parked on the final doesn't send everyone around.
     */
    private fun windshear(p: Plane, along: Double): Boolean {
        if (along >= 3) { p.windshearDrawn = null; return false }
        val level = WeatherSystem.levelAt(weather, p.pos)?.takeIf { it >= WxLevel.HEAVY } ?: return false
        if (p.windshearDrawn?.let { it >= level } == true) return false
        p.windshearDrawn = level
        if (simTime - lastWindshearAt < WINDSHEAR_GAP_S) return false
        val hit = rnd.nextDouble() < if (level == WxLevel.EXTREME) 0.2 else 0.07
        if (hit) lastWindshearAt = simTime
        return hit
    }

    /**
     * Tower's go-around for a handed-off arrival catching up the one ahead on the same final: inside the minimum plus a
     * small margin and less than 1000 ft apart, it is sent around before separation is lost.
     */
    private fun tooCloseBehind(p: Plane, r: Runway, along: Double) = active().any { o ->
        o !== p && o.fsm.rwy?.id == r.id && o.phase.onLocaliser && abs(o.alt - p.alt) < VERTICAL_SEP_FT - 1 &&
            o.ilsGeometry(r).first.let { ahead -> ahead < along && along - ahead < LATERAL_SEP_NM + TOWER_GA_MARGIN_NM }
    }

    fun runwayBusy(r: Runway) = (runwayBusyUntil[r.id] ?: -1.0) > simTime

    /** The landed aircraft on [r] has reached its exit and is turning off. */
    private fun vacating(r: Runway) = planes.any { o -> o.ground?.let { it.rwy.id == r.id && it.stage == GroundStage.TAXI_IN && !it.vacated } == true }

    /** Physics: derive targets from the state, then move. */
    fun fly(p: Plane, dt: Double) {
        val ph = p.phase
        var tgtHdg = p.cmdHdg
        var tgtAlt = p.cmdAlt
        var tgtIas = p.cmdIas
        var turnDir = p.turnDir
        var descentFpm = p.type.descentFpm.toDouble()
        val fix = p.fsm.fix
        val r = p.fsm.rwy
        when {
            ph == Phase.DEPARTING && p.sid != null -> {
                val s = p.sid!!
                val leg = s.legs[p.sidLeg]
                turnDir = null; tgtHdg = (leg.fix.pos - p.pos).bearing()
                if ((leg.fix.pos - p.pos).len() < 1.5) {
                    if (p.sidLeg < s.legs.lastIndex) p.sidLeg++
                    // the end of the SID: handed off if at 10000 ft or above, else on along the last track
                    else if (p.alt >= 10000) p.sidDone = true
                    else { p.cmdHdg = p.hdg; p.sid = null }
                }
            }
            ph == Phase.DEPARTING -> { turnDir = null; tgtHdg = p.cmdHdg }
            ph == Phase.ON_STAR -> {
                tgtHdg = (p.fsm.legFix.pos - p.pos).bearing(); turnDir = null
                val legs = p.fsm.star.legs.drop(p.fsm.leg)
                // descend via the STAR: towards the next altitude constraint, never climbing for it
                // a constraint above the present altitude means "maintain": an arrival never climbs for its STAR
                // only once cleared "descend via STAR"; until then it keeps its level and speed
                // an approach clearance on the STAR includes descent on the published procedure
                val cleared = p.fsm.rwy != null
                if ((p.viaStar || cleared) && !p.altAssigned) {
                    val proc = if (cleared) p.fsm.procLegs.mapNotNull { it.altFt } + interceptAlt(p.fsm.rwy!!).toInt() else emptyList()
                    val next = (legs.mapNotNull { it.altFt } + proc).firstOrNull()?.toDouble() ?: p.fsm.star.legs.mapNotNull { it.altFt }.minOrNull()?.toDouble() ?: p.alt
                    tgtAlt = next.coerceAtMost(p.alt).coerceAtLeast(p.viaFloor ?: 0.0); p.cmdAlt = tgtAlt
                }
                if (p.viaStar && !p.speedAssigned) tgtIas = p.viaSpeed ?: legs.firstNotNullOfOrNull { it.speedKt }?.toDouble() ?: p.cmdIas
            }
            ph == Phase.DIRECT && fix != null -> { tgtHdg = (fix.pos - p.pos).bearing(); turnDir = null }
            ph == Phase.DEVIATING -> { tgtHdg = p.devHdg; turnDir = null }
            ph == Phase.ORBITING -> {
                // keep turning at standard rate; count the degrees
                turnDir = p.orbitDir; tgtHdg = norm360(p.hdg + if (p.orbitDir == 'L') -90.0 else 90.0)
                p.orbitTurned += 3.0 * dt
            }
            ph == Phase.APPROACH_TRANSITION && p.fsm.procFix != null -> {
                tgtHdg = (p.fsm.procFix!!.pos - p.pos).bearing(); turnDir = null
                val legs = p.fsm.procLegs.drop(p.fsm.procLeg)
                // descend on the procedure, never climbing for a constraint
                if (!p.altAssigned) { tgtAlt = legs.firstNotNullOfOrNull { it.altFt }?.toDouble()?.coerceAtMost(p.alt) ?: p.alt; p.cmdAlt = tgtAlt }
                if (!p.speedAssigned) legs.firstNotNullOfOrNull { it.speedKt }?.let { tgtIas = it.toDouble(); p.cmdIas = tgtIas }
            }
            ph == Phase.HOLDING && p.fsm.holdFix != null -> {
                val hf = p.fsm.holdFix!!
                val toFix = hf.pos - p.pos
                val side = if (p.fsm.holdLeft) 'L' else 'R'
                val other = if (p.fsm.holdLeft) 'R' else 'L'
                val outbound = norm360(p.fsm.holdInbound + 180)
                // the entry is decided by the heading on the way to the fix (70° line through the fix, ICAO sectors)
                if (p.fsm.holdLeg == HoldLeg.ENTRY) p.holdEntry = holdEntryFor(p.hdg, p.fsm.holdInbound, p.fsm.holdLeft)
                when {
                    // the leg is the HOLDING sub-state: over the fix → outbound, time up → inbound
                    p.fsm.holdLeg == HoldLeg.OUTBOUND || p.fsm.holdLeg != HoldLeg.OUTBOUND && toFix.len() < 1.0 -> when (p.holdEntry) {
                        // teardrop: 30° off the outbound onto the holding side, then the turn in the pattern direction
                        HoldEntry.TEARDROP -> { tgtHdg = norm360(outbound + if (p.fsm.holdLeft) 30.0 else -30.0); turnDir = null }
                        // parallel: outbound on the non-holding side, turning against the pattern
                        HoldEntry.PARALLEL -> { tgtHdg = outbound; turnDir = other }
                        HoldEntry.DIRECT -> { tgtHdg = outbound; turnDir = side }
                    }
                    else -> {
                        tgtHdg = toFix.bearing()
                        // back from a parallel entry the turn is against the pattern (more than 180°), else with it
                        turnDir = if (p.fsm.holdLeg == HoldLeg.INBOUND && abs(angleDiff(p.hdg, tgtHdg)) > 90)
                            (if (p.holdEntry == HoldEntry.PARALLEL) other else side) else null
                        // established in the pattern once on the way back: every later lap is the standard racetrack
                        if (p.fsm.holdLeg == HoldLeg.INBOUND && abs(angleDiff(p.hdg, tgtHdg)) < 30) p.holdEntry = HoldEntry.DIRECT
                    }
                }
                if (!p.speedAssigned) { tgtIas = min(p.cmdIas, min(210.0, p.fsm.holdMaxKt ?: 210.0)); p.cmdIas = tgtIas }
            }
            // vectored onto the localiser: the autopilot holds the heading until the turn-on point for its intercept
            // angle, then turns onto the course; any angle up to 90° is captured, not only shallow ones
            ph == Phase.INTERCEPTING && !p.ownIntercept && r != null -> {
                val (_, xt) = p.ilsGeometry(r)
                val angle = rad(abs(angleDiff(p.hdg, r.course)))
                val lead = p.ias / 188.5 * (1 - kotlin.math.cos(angle)) + 0.3   // standard-rate turn radius × (1 − cos θ)
                if (abs(xt) <= lead) { tgtHdg = norm360(r.course - (xt * 45).coerceIn(-30.0, 30.0)); turnDir = null }
            }
            (ph == Phase.CLEARED || ph == Phase.INTERCEPTING) && p.ownIntercept && r != null -> {
                val (_, xt) = p.ilsGeometry(r)
                tgtHdg = norm360(r.course - (xt * 45).coerceIn(-30.0, 30.0)); turnDir = null
            }
            ph == Phase.VISUAL && r != null -> {
                val (along, xt) = p.ilsGeometry(r)
                // straight in when already lined up in front of the runway, else to a point on a 4 NM final (a base turn)
                val join = r.thr + unit(r.course + 180).let { Vec(it.x * VISUAL_JOIN_NM, it.y * VISUAL_JOIN_NM) }
                val toJoin = (join - p.pos).len()
                val straightIn = along > VISUAL_JOIN_MIN_NM && abs(xt) < 1.5 && abs(angleDiff(p.hdg, r.course)) < 45
                turnDir = null
                tgtHdg = if (straightIn || toJoin < 1.2) norm360(r.course - (xt * 45).coerceIn(-30.0, 30.0)) else (join - p.pos).bearing()
                // ~300 ft/NM down the remaining track miles, never climbing
                val trackNm = if (straightIn) along else toJoin + VISUAL_JOIN_NM
                tgtAlt = min(p.alt, r.elevationFt + trackNm * GS_FT_PER_NM); p.cmdAlt = tgtAlt
                tgtIas = when { p.speedAssigned -> p.cmdIas; trackNm < 8 -> 180.0; else -> min(p.cmdIas, 210.0) }
            }
            ph == Phase.TCAS_RA -> {
                tgtHdg = p.hdg; turnDir = null
                tgtAlt = p.alt + p.fsm.raSense * 1000; descentFpm = 2500.0
            }
            ph.onLocaliser && r != null -> {
                val (along, xt) = p.ilsGeometry(r)
                tgtHdg = norm360(r.course - (xt * 60).coerceIn(-30.0, 30.0)); turnDir = null
                if (p.fsm.onGs) { tgtAlt = max(r.elevationFt + along * GS_FT_PER_NM, r.elevationFt.toDouble()); descentFpm = 1500.0 }
                else if (ph == Phase.HANDED_OFF) tgtAlt = min(p.cmdAlt, p.alt)
                tgtIas = if (along < 5) p.type.vapp.toDouble() else min(p.cmdIas, 180.0)
            }
            else -> {}
        }
        // speed limits: 250 kt below FL100 unless a speed was assigned or restrictions were lifted;
        // "no speed restriction" flies the type's high descent speed until cleared for the approach
        if (p.fsm.speedUnrestricted && !ph.onLocaliser && ph != Phase.HOLDING) {
            tgtIas = if (ph == Phase.CLEARED || ph == Phase.INTERCEPTING || ph == Phase.VISUAL) min(highSpeed(p), 220.0) else highSpeed(p)
            p.cmdIas = tgtIas
        } else if (!p.speedAssigned && !ph.onLocaliser && p.alt < 10000 && tgtIas > 250) tgtIas = 250.0
        // turn: 3°/s standard rate, in the commanded direction if any
        val step = 3.0 * dt
        val remaining = when (turnDir) {
            'R' -> norm360(tgtHdg - p.hdg)
            'L' -> -norm360(p.hdg - tgtHdg)
            else -> angleDiff(p.hdg, tgtHdg)
        }
        if (abs(remaining) <= step) { p.hdg = tgtHdg; p.turnDir = null }
        else p.hdg = norm360(p.hdg + sign(remaining) * step)
        // speed
        val dv = tgtIas - p.ias
        val acc = if (dv > 0) 1.5 else 1.0
        p.ias = if (abs(dv) <= acc * dt) tgtIas else p.ias + sign(dv) * acc * dt
        // altitude
        val dh = tgtAlt - p.alt
        var climbFpm = if (ph == Phase.TCAS_RA) 2500.0 else p.type.climbFpm.toDouble()
        // expedite: 1.6x the normal rate (speed brakes on the way down) or the given rate, until the level
        p.expediteFpm?.let { x ->
            if (abs(dh) < 50) p.expediteFpm = null
            else if (ph != Phase.TCAS_RA && !(ph == Phase.ON_GLIDESLOPE && p.fsm.onGs)) {
                if (dh > 0) climbFpm = max(climbFpm * 1.6, x) else descentFpm = max(descentFpm * 1.6, x)
            }
        }
        val maxDh = (if (dh > 0) climbFpm else descentFpm) / 60.0 * dt
        val before = p.alt
        p.alt = if (abs(dh) <= maxDh) tgtAlt else p.alt + sign(dh) * maxDh
        p.vs = (p.alt - before) / dt * 60
        // move: air vector (TAS ≈ IAS + 2 % per 1000 ft) plus wind
        val tasNmS = p.ias * (1 + p.alt / 1000 * 0.02) / 3600
        val w = windVec()
        p.vel = unit(p.hdg).let { Vec(it.x * tasNmS + w.x, it.y * tasNmS + w.y) }
        p.pos = p.pos + Vec(p.vel.x * dt, p.vel.y * dt)
        trackStats(p, dt)
    }

    /**
     * Track miles, level-offs (level more than a minute below FL100 before the localiser for an arrival, below FL240
     * for a departure) and unexcused delay (holding or orbiting with no traffic ahead to make room for).
     */
    private fun trackStats(p: Plane, dt: Double) {
        val st = p.stats
        if (st.nominalNm == null && !p.departure) st.nominalNm = nominalTrack(p)
        st.trackNm += p.vel.len() * dt
        val ceiling = if (p.departure) 24000.0 else 10000.0
        val level = abs(p.vs) < 100 && p.alt < ceiling && p.alt > MISSED_APPROACH_ALT + 500 && !p.phase.onLocaliser && p.phase != Phase.VISUAL
        if (!level) st.levelSince = null
        else if (st.levelSince == null) st.levelSince = simTime
        else if (simTime - st.levelSince!! > 60 && !st.levelCounted) { st.levelOffs++; st.levelCounted = true }
        if (!level) st.levelCounted = false
        if ((p.phase == Phase.HOLDING || p.phase == Phase.ORBITING) && !st.delayExcused) st.delayS += dt
    }

    /** The published way in: to the STAR entry, along the STAR, then straight to the runway threshold. */
    private fun nominalTrack(p: Plane): Double {
        val legs = p.fsm.star.legs
        val rwy = air.runway(p.expectedRunway)
        return (legs.first().fix.pos - p.pos).len() + legs.zipWithNext { a, b -> (b.fix.pos - a.fix.pos).len() }.sum() +
            (rwy?.let { (legs.last().fix.pos - it.thr).len() } ?: 0.0)
    }

    /** An arrival for the same runway ahead that [p] is within twice the in-trail minimum of: delay it causes is excused. */
    private fun trafficAhead(p: Plane): Boolean {
        val r = air.runway(p.expectedRunway) ?: return false
        val now = toThreshold(p, r)
        return active().any { o ->
            o !== p && !o.departure && o.expectedRunway == r.id &&
                toThreshold(o, r).let { ahead -> ahead < now && now - ahead < 2 * max(LATERAL_SEP_NM, wakeSpacing(o.type, p.type)) }
        }
    }

    /** The efficiency, descent, delay and workload items of a landed arrival (see the HELP page's scoring section). */
    private fun arrivalDebrief(p: Plane) {
        val st = p.stats
        st.nominalNm?.let { nominal ->
            val extra = st.trackNm - nominal
            val pts = (5 - extra / 4).roundToInt().coerceIn(-5, 5)
            if (pts != 0) award(if (pts > 0) points(pts) else pts, "efficiency", listOf(p),
                "${p.callsign} flew %.0f NM, %s the published %.0f".fmt(st.trackNm, if (extra < 0) "%.0f less than".fmt(-extra) else "%.0f more than".fmt(extra), nominal))
        }
        if (st.levelOffs == 0) award(points(2), "descent", listOf(p), "${p.callsign} continuous descent")
        (st.delayS / 120).toInt().coerceAtMost(5).takeIf { it > 0 }?.let {
            award(-it, "delay", listOf(p), "${p.callsign} %.0f min holding or orbiting with nobody ahead".fmt(st.delayS / 60))
        }
        (st.instructions - INSTRUCTION_BUDGET).coerceIn(0, 5).takeIf { it > 0 }?.let {
            award(-it, "workload", listOf(p), "${p.callsign} ${st.instructions} instructions (budget $INSTRUCTION_BUDGET)")
        }
    }

    private fun checkSeparation(ev: MutableList<Event>) {
        val a = active()
        val now = mutableSetOf<Pair<String, String>>()
        for (i in a.indices) for (j in i + 1 until a.size) {
            val p = a[i]; val q = a[j]
            // independent parallel approaches are exempt
            if (p.phase.onLocaliser && q.phase.onLocaliser && p.fsm.rwy?.id != q.fsm.rwy?.id) continue
            if (p.ai && q.ai) continue
            if ((p.pos - q.pos).len() < LATERAL_SEP_NM && abs(p.alt - q.alt) < VERTICAL_SEP_FT - 1) {
                val key = listOf(p.callsign, q.callsign).sorted().let { it[0] to it[1] }
                now += key
                if (key !in conflicts) {
                    award(-5, "sep_loss", listOf(p, q), "separation loss ${key.first}/${key.second}, %.1f NM / %d ft".fmt((p.pos - q.pos).len(), (abs(p.alt - q.alt) / 100).roundToInt() * 100))
                    ev += Event.SepLoss(p, q); sepLosses++
                }
            }
        }
        conflicts.retainAll(now); conflicts += now
    }

    fun stateLabel(p: Plane): String = when (p.phase) {
        Phase.ON_STAR -> "*" + p.fsm.legFix.name
        Phase.VECTORED -> "H%03d".fmt(p.cmdHdg.roundToInt())
        Phase.DIRECT -> p.fsm.fix?.name ?: "DCT"
        Phase.DEVIATING -> "WX%s%02d".fmt(p.devDir, p.devDeg)
        Phase.APPROACH_TRANSITION -> "A${p.fsm.rwy?.id}>${p.fsm.procFix?.name}"
        Phase.HOLDING -> "HLD ${p.fsm.holdFix?.name}"
        Phase.DEPARTING -> "DEP"
        Phase.ORBITING -> "ORB${p.orbitDir}${p.orbitCount ?: "*"}"
        Phase.CLEARED -> "C${p.fsm.rwy?.id}"
        Phase.INTERCEPTING -> "I${p.fsm.rwy?.id}"
        Phase.VISUAL -> "V${p.fsm.rwy?.id}"
        Phase.ESTABLISHED -> "L${p.fsm.rwy?.id}"
        Phase.ON_GLIDESLOPE -> "G${p.fsm.rwy?.id}"
        Phase.HANDED_OFF -> "TWR"
        Phase.GO_AROUND -> "GA"
        Phase.LANDED -> "LND"
        Phase.LEFT_SECTOR -> "OUT"
        Phase.TCAS_RA -> if (p.fsm.raSense > 0) "RA↑" else "RA↓"
        Phase.COLLIDED -> "XXX"
    }

    fun renderScope(speed: Int): String {
        val sb = StringBuilder()
        sb.append("${air.def.iata} APP  ${air.flowName(otherFlow)}  x$speed  T+${simTime.toInt() / 60}m  WIND %03d/%02d\n".fmt(windFrom.roundToInt().let { if (it == 0) 360 else it }, windKt.roundToInt()))
        gameOver?.let { sb.append("\n$it — GAME OVER\n\n") }
        runwayBusyUntil.filter { it.value > simTime }.forEach { (id, t) -> sb.append("RWY $id occupied %.0fs\n".fmt(t - simTime)) }
        sb.append("CS       TYP  ALT   ↕ HDG SPD  DST/BRG  CLR\n")
        val conflicted = conflicts.flatMap { listOf(it.first, it.second) }.toSet()
        for (p in active().sortedBy { it.pos.len() }) {
            val trend = when { p.vs > 100 -> "↑"; p.vs < -100 -> "↓"; else -> " " }
            val mark = if (p.callsign in conflicted) "!" else if (p.emergency != null && p.callsign !in emergencyAt) "E" else " "
            sb.append("%s%-7s %-4s %-5s %s %03d %3d %4.1f/%03d %s\n".fmt(
                mark, p.callsign, p.type.code, altLabel(p.alt), trend,
                p.hdg.roundToInt().let { if (it == 0) 360 else it }, p.ias.roundToInt(),
                p.pos.len(), p.pos.bearing().roundToInt(), stateLabel(p)))
        }
        if (active().isEmpty()) sb.append("  (no traffic)\n")
        if (conflicts.isNotEmpty()) sb.append("\n⚠ CONFLICT: " + conflicts.joinToString { "${it.first}/${it.second}" } + "\n")
        sb.append("\nScore $score · landed $landed\n")
        log.forEach { sb.append("· $it\n") }
        return sb.toString()
    }
}


/** A type's high-speed descent: well inside its maximum, never above 320 kt. */
fun highSpeed(p: Plane) = min(p.type.vmax - 20.0, 320.0)

/** Mean seconds between recorded spawn times (null for fewer than two). */
fun averageGap(times: List<Double>): Double? = if (times.size < 2) null else (times.max() - times.min()) / (times.size - 1)

enum class HoldEntry { DIRECT, TEARDROP, PARALLEL }

/**
 * ICAO hold entry from the heading flown to the fix. For right turns (mirrored for left), relative to the inbound course:
 * within 70° on the non-holding side through 110° on the holding side → direct; the 70° beyond that on the holding side
 * (from behind) → teardrop; the rest, from the non-holding side → parallel.
 */
fun holdEntryFor(hdg: Double, inbound: Double, left: Boolean): HoldEntry {
    val d = angleDiff(inbound, hdg).let { if (left) -it else it } // > 0: heading turned towards the holding side
    return when {
        d in -70.0..110.0 -> HoldEntry.DIRECT
        d > 110.0 -> HoldEntry.TEARDROP
        else -> HoldEntry.PARALLEL
    }
}
