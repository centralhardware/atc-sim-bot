package atc

import ru.nsk.kstatemachine.event.Event
import ru.nsk.kstatemachine.state.*
import ru.nsk.kstatemachine.statemachine.ProcessingResult
import ru.nsk.kstatemachine.statemachine.StateMachine
import ru.nsk.kstatemachine.statemachine.createStdLibStateMachine
import ru.nsk.kstatemachine.statemachine.processEventBlocking
import ru.nsk.kstatemachine.transition.noTransition
import ru.nsk.kstatemachine.transition.onTriggered
import ru.nsk.kstatemachine.transition.targetState

/** The lateral modes an orbit may interrupt: children of the flight region's NAV state, which keeps their history. */
val NAV_PHASES = setOf(Phase.ON_STAR, Phase.VECTORED, Phase.DIRECT, Phase.APPROACH_TRANSITION, Phase.HOLDING, Phase.CLEARED, Phase.DEVIATING)

/** Plane phases; each is one KStateMachine state of the same name. */
enum class Phase {
    /** Flying its STAR on its own: legs with their altitude/speed constraints, until vectored. */
    ON_STAR,
    /** Under ATC vectors: flies the commanded heading. */
    VECTORED,
    DIRECT,
    /** Cleared for an approach via a transition: flies the procedure legs with their constraints on its own. */
    APPROACH_TRANSITION,
    /** Holding over a fix as published (racetrack). */
    HOLDING,
    /** Just airborne: climbing on runway heading to the initial altitude, waiting for ATC. */
    DEPARTING,
    /** Delaying 360° turns; afterwards back to the lateral mode it was in. */
    ORBITING,
    /** Approved weather deviation: flies its offset heading until clear of the cell. */
    DEVIATING,
    /** Cleared for the ILS but not yet converging on the localiser; still flies the last heading. */
    CLEARED,
    /** Cleared and converging on the localiser inside the capture zone. */
    INTERCEPTING,
    /** Cleared for a visual approach: the crew flies itself to a 3–5 NM final, then on as on the glide path. */
    VISUAL,
    /** Localiser captured, glideslope not yet. */
    ESTABLISHED,
    ON_GLIDESLOPE,
    /** With tower: flies the approach on its own, takes no approach instructions. */
    HANDED_OFF,
    /** Climbing on runway heading to the missed-approach altitude. */
    GO_AROUND,
    /** Following a TCAS resolution advisory: ignores ATC, climbs or descends away from the threat. */
    TCAS_RA,
    LANDED,
    LEFT_SECTOR,
    COLLIDED;

    val terminal get() = this == LANDED || this == LEFT_SECTOR || this == COLLIDED
    val onLocaliser get() = this == ESTABLISHED || this == ON_GLIDESLOPE || this == HANDED_OFF
}

/** What the sim measured this tick. [goAround] is the reason the approach must be abandoned, if any. */
data class Facts(
    val outOfSector: Boolean = false,
    val collided: Boolean = false,
    /** TCAS RA sense for this plane: +1 climb, −1 descend, 0 no advisory. */
    val raSense: Int = 0,
    /** The TCAS threat has passed. */
    val raClear: Boolean = false,
    val fixReached: Boolean = false,
    /** Converging on the cleared localiser, within the intercept zone. */
    val inInterceptZone: Boolean = false,
    val locCapture: Boolean = false,
    val gsCapture: Boolean = false,
    val atThreshold: Boolean = false,
    val goAround: String? = null,
    val missedApproachAltReached: Boolean = false,
    /** Deviating and the weather is no longer ahead. */
    val weatherClear: Boolean = false,
    /** The ordered number of orbits is flown. */
    val orbitDone: Boolean = false,
    /** Sim time, for timed legs. */
    val now: Double = 0.0,
    /** Holding: over the hold fix, and the outbound leg's time is up. */
    val holdFixReached: Boolean = false,
    val holdOutboundDone: Boolean = false,
)

// Machine events. Fix and runway are resolved before they reach the machine.
sealed interface AtcEvent : Event
object HeadingEvent : AtcEvent
object AltitudeEvent : AtcEvent
object SpeedEvent : AtcEvent
/** [starLeg] is the index of [fix] among the plane's remaining STAR legs, if it is one. */
class DirectEvent(val fix: Fix, val starLeg: Int? = null) : AtcEvent
/** Rejoin the STAR at leg [leg]. */
class ResumeStarEvent(val leg: Int) : AtcEvent
/** A different STAR, joined at [leg]. */
class StarEvent(val star: Star, val leg: Int) : AtcEvent
/** [legs]: procedure legs when cleared "via" a transition; [missed]: the published missed approach hold fix. */
class IlsEvent(val rwy: Runway, val legs: List<StarLeg> = emptyList(), val missed: Fix? = null, val missedInbound: Double = 0.0, val missedLeft: Boolean = false) : AtcEvent
/** Visual approach clearance; the field-in-sight check is the sim's, before the event. */
class VisualEvent(val rwy: Runway) : AtcEvent
class HoldEvent(val fix: Fix, val inbound: Double, val left: Boolean = false, val outboundS: Double = 120.0, val maxKt: Double? = null) : AtcEvent
object GoAroundEvent : AtcEvent
object HandoffEvent : AtcEvent
object DeviationEvent : AtcEvent
object OrbitEvent : AtcEvent
/** Sim-internal: the plane is a departure (sent once at spawn). */
object DepartEvent : Event
class Sensed(val facts: Facts) : Event

/** Who works the aircraft: the player, the AI approach or departure controller, or no one here any more. */
enum class Owner { UNASSIGNED, OURS, AI_APPROACH, AI_DEPARTURE, TRANSFERRED }

// Ownership region events
sealed interface OwnerEvent : Event
/** Sent once at spawn. */
class AssignEvent(val to: Owner) : OwnerEvent
/** Handed to tower or the next sector, or gone: no longer ours or the AI's. */
object TransferEvent : OwnerEvent

/**
 * Vertical mode. INIT until the first tick decides (a scenario may clear arrivals "descend via STAR" from the start);
 * OWN keeps the present level (or flies a cleared procedure's published levels); ASSIGNED flies the controller's level;
 * VIA_STAR descends via the STAR's published constraints.
 */
enum class VerticalMode { INIT, OWN, ASSIGNED, VIA_STAR }

// Vertical / speed region events
sealed interface ModeEvent : Event
class VerticalInitEvent(val viaStar: Boolean) : ModeEvent
object AssignAltEvent : ModeEvent
object ReleaseAltEvent : ModeEvent
object ViaStarEvent : ModeEvent
object ReleaseViaEvent : ModeEvent
object AssignSpeedEvent : ModeEvent
object ReleaseSpeedEvent : ModeEvent
/** "No speed restriction": ATC, STAR and 250-below-FL100 limits lifted until a speed or "resume normal speed". */
object NoSpeedRestrictionEvent : ModeEvent
/** "Resume normal speed": back to published speeds (from an assigned or unrestricted speed). */
object ResumeNormalSpeedEvent : ModeEvent

/** The racetrack leg being flown, a sub-state of HOLDING. */
enum class HoldLeg { ENTRY, OUTBOUND, INBOUND }

/** One-off pilot calls a plane makes at most once (re-armed by an "expect … later"). */
enum class RadioCall { DIRECT, DESCENT, DEVIATION, HIGH_SPEED, RIDE_REPORT, RUNWAY_IN_SIGHT }
/** Calls the pilot owes the controller after something happened. */
enum class DueCall { FURTHER_ROUTING, CLEAR_OF_WEATHER, ORBIT_COMPLETE }

// Radio region events, one family per sub-region
sealed interface RadioEvent : Event
class RequestMadeEvent(val text: String) : RadioEvent
/** Refused until [until]; [later]: "expect … in N", so the refused call is re-armed. */
class RequestRefusedEvent(val until: Double, val later: Boolean) : RadioEvent
object RequestGrantedEvent : RadioEvent
class RequestClockEvent(val now: Double) : RadioEvent
class ReportSentEvent(val at: Double) : RadioEvent
object ReportAckEvent : RadioEvent
object ReportLapsedEvent : RadioEvent
class MisheardEvent(val cmd: Cmd) : RadioEvent
object ReadbackCorrectEvent : RadioEvent
object InitialCallEvent : RadioEvent
class CallMadeEvent(val call: RadioCall) : RadioEvent
class ReArmEvent(val call: RadioCall) : RadioEvent
class HigherAskedEvent(val level: Double?) : RadioEvent
class CallDueEvent(val call: DueCall) : RadioEvent
class DevRequestEvent(val degrees: Int, val side: Char) : RadioEvent
object DevAnsweredEvent : RadioEvent
class DueCallMadeEvent(val call: DueCall) : RadioEvent
object LevelReportDueEvent : RadioEvent
object LevelReportedEvent : RadioEvent

/** Ground region states, after landing. AIRBORNE until touchdown; GONE once the aircraft has shut down at its stand. */
enum class GroundStage { AIRBORNE, ROLLOUT, TAXI_IN, PARKED, GONE }

// Ground region events: disjoint from the flight region's (one event may fire only one transition in the machine)
sealed interface GroundEvent : Event
object TouchdownEvent : GroundEvent
object ExitReachedEvent : GroundEvent
object AtStandEvent : GroundEvent
object ShutdownEvent : GroundEvent

/** The per-plane state machine plus the data its states carry. Physics reads [phase] and these fields; it never changes them. */
class PlaneFsm(initialStar: Star) {
    /** The arrival route; ATC may re-assign it ([StarEvent]). */
    var star: Star = initialStar; private set
    var fix: Fix? = null; private set
    /** Index of the STAR leg being flown. */
    var leg = 0; private set
    var rwy: Runway? = null; private set
    var onGs = false; private set
    var goAroundReason = ""; private set
    var raSense = 0; private set
    /** The phase the RA interrupted; the plane returns to it when clear of conflict. */
    var beforeRa = Phase.VECTORED; private set
    /** The lateral mode an orbit interrupted. */
    var beforeOrbit = Phase.VECTORED; private set

    /** Approach procedure legs and the one being flown. */
    var procLegs: List<StarLeg> = emptyList(); private set
    var procLeg = 0; private set
    var missedFix: Fix? = null; private set
    private var missedInbound = 0.0
    private var missedLeft = false
    var holdFix: Fix? = null; private set
    var holdInbound = 0.0; private set
    /** Left-hand pattern (published as such); otherwise standard right turns. */
    var holdLeft = false; private set
    /** Outbound leg time (published, else the simulator's 2 min) and the hold's speed limit. */
    var holdOutboundS = 120.0; private set
    var holdMaxKt: Double? = null; private set
    var holdLeg = HoldLeg.ENTRY; private set
    /** End of the current outbound leg. */
    var holdOutUntil = 0.0; private set
    /** A pending weather deviation request: degrees and side. */
    var devRequest: Pair<Int, Char>? = null; private set
    val procFix: Fix? get() = procLegs.getOrNull(procLeg)?.fix
    val lastProcLeg get() = procLeg >= procLegs.lastIndex

    private var currentPhase = Phase.ON_STAR
    private var currentGround = GroundStage.AIRBORNE
    val ground: GroundStage get() = currentGround
    private var currentVertical = VerticalMode.INIT
    val vertical: VerticalMode get() = currentVertical
    var speedAssigned = false; private set
    var speedUnrestricted = false; private set

    // ---- radio region data (each value belongs to the sub-state that holds it) ----
    var requestState = "REQ_IDLE"; private set
    var requestText: String? = null; private set
    private var cooldownUntil = 0.0
    val requestBlockedUntil get() = if (requestState == "REQ_COOLDOWN" || requestState == "REQ_EXPECT_LATER") cooldownUntil else 0.0
    var reportSentAt: Double? = null; private set
    var misheard: Cmd? = null; private set
    var contacted = false; private set
    private val made = mutableSetOf<RadioCall>()
    fun made(c: RadioCall) = c in made
    var askedHigherAt: Double? = null; private set
    private val due = mutableListOf<DueCall>()
    fun due(c: DueCall) = c in due
    var levelReportDue = false; private set

    private var currentOwner = Owner.UNASSIGNED
    val owner: Owner get() = currentOwner
    /** The owner before the transfer: the AI's traffic stays the AI's for scoring after the handoff. */
    var transferredFrom = Owner.UNASSIGNED; private set
    val ai get() = (if (currentOwner == Owner.TRANSFERRED) transferredFrom else currentOwner).let { it == Owner.AI_APPROACH || it == Owner.AI_DEPARTURE }
    val legFix: Fix get() = star.legs[leg.coerceAtMost(star.legs.lastIndex)].fix
    val lastLeg get() = leg >= star.legs.lastIndex
    fun onStarAhead(f: Fix) = star.legs.drop(leg).any { it.fix === f }

    /**
     * Parallel regions, each with its own events: "flight" (the flight phases) and "ground" (after landing).
     */
    val machine: StateMachine = createStdLibStateMachine("plane", childMode = ChildMode.PARALLEL) {
        // ---- vertical mode region ----
        with(addState(DefaultState("vertical"))) {
            val v = VerticalMode.entries.associateWith { m ->
                (if (m == VerticalMode.INIT) addInitialState(DefaultState("V_${m.name}")) else addState(DefaultState("V_${m.name}")))
                    .also { st -> st.onEntry { currentVertical = m } }
            }
            v.getValue(VerticalMode.INIT).transitionOn<VerticalInitEvent> {
                targetState = { v.getValue(if (event.viaStar) VerticalMode.VIA_STAR else VerticalMode.OWN) }
            }
            for ((m, st) in v) {
                // a level from the controller, or "descend via", from any mode (again: a new level or a renewed via)
                if (m == VerticalMode.ASSIGNED) st.transition<AssignAltEvent>() else st.transition<AssignAltEvent> { targetState = v.getValue(VerticalMode.ASSIGNED) }
                if (m == VerticalMode.VIA_STAR) st.transition<ViaStarEvent>() else st.transition<ViaStarEvent> { targetState = v.getValue(VerticalMode.VIA_STAR) }
            }
            v.getValue(VerticalMode.ASSIGNED).transition<ReleaseAltEvent> { targetState = v.getValue(VerticalMode.OWN) }
            v.getValue(VerticalMode.VIA_STAR).transition<ReleaseViaEvent> { targetState = v.getValue(VerticalMode.OWN) }
        }
        // ---- speed mode region ----
        with(addState(DefaultState("speed"))) {
            val own = addInitialState(DefaultState("SPEED_OWN")); val assigned = addState(DefaultState("SPEED_ASSIGNED"))
            val free = addState(DefaultState("SPEED_UNRESTRICTED"))
            own.onEntry { speedAssigned = false; speedUnrestricted = false }
            assigned.onEntry { speedAssigned = true; speedUnrestricted = false }
            free.onEntry { speedAssigned = false; speedUnrestricted = true }
            own.transition<AssignSpeedEvent> { targetState = assigned }
            assigned.transition<AssignSpeedEvent>()
            assigned.transition<ReleaseSpeedEvent> { targetState = own }
            free.transition<AssignSpeedEvent> { targetState = assigned }
            own.transition<NoSpeedRestrictionEvent> { targetState = free }
            assigned.transition<NoSpeedRestrictionEvent> { targetState = free }
            assigned.transition<ResumeNormalSpeedEvent> { targetState = own }
            free.transition<ResumeNormalSpeedEvent> { targetState = own }
            // an approach clearance's release of the assigned speed leaves an unrestricted one alone
            free.transition<ReleaseSpeedEvent>()
        }

        // ---- radio region: parallel sub-regions, each driven by its own events ----
        with(addState(DefaultState("radio", childMode = ChildMode.PARALLEL))) {
            // the pilot's request: idle → requested → granted (idle) / refused (cooldown or expect-later) → idle
            with(addState(DefaultState("request"))) {
                fun sub(n: String, initial: Boolean = false) = (if (initial) addInitialState(DefaultState(n)) else addState(DefaultState(n))).also { st -> st.onEntry { requestState = n } }
                val idle = sub("REQ_IDLE", true); val requested = sub("REQ_REQUESTED"); val cooldown = sub("REQ_COOLDOWN"); val later = sub("REQ_EXPECT_LATER")
                requested.onExit { requestText = null }
                idle.transition<RequestMadeEvent> { targetState = requested }.onTriggered { requestText = it.event.text }
                requested.transition<RequestMadeEvent>().onTriggered { requestText = it.event.text }
                requested.transition<RequestGrantedEvent> { targetState = idle }
                for (from in listOf(idle, requested, cooldown, later)) from.transitionOn<RequestRefusedEvent> {
                    targetState = { if (event.later) later else cooldown }
                }.onTriggered { e ->
                    // "expect … later": the refused call may be made again once the time is up
                    if (e.event.later) requestText?.let { t ->
                        if ("direct" in t) made -= RadioCall.DIRECT
                        if ("high speed" in t) made -= RadioCall.HIGH_SPEED
                        if ("climb" in t || "higher" in t) askedHigherAt = null
                    }
                    cooldownUntil = e.event.until
                }
                for (from in listOf(cooldown, later)) from.transition<RequestClockEvent> { guard = { event.now >= cooldownUntil }; targetState = idle }
            }
            // a pilot report awaiting the controller's acknowledgement
            with(addState(DefaultState("report"))) {
                val quiet = addInitialState(DefaultState("REPORT_QUIET")); val awaiting = addState(DefaultState("REPORT_AWAITING"))
                quiet.onEntry { reportSentAt = null }
                quiet.transition<ReportSentEvent> { targetState = awaiting }.onTriggered { reportSentAt = it.event.at }
                awaiting.transition<ReportSentEvent>().onTriggered { reportSentAt = it.event.at }
                awaiting.transition<ReportAckEvent> { targetState = quiet }
                awaiting.transition<ReportLapsedEvent> { targetState = quiet }
            }
            // a misheard readback, flown wrongly until corrected
            with(addState(DefaultState("readback"))) {
                val good = addInitialState(DefaultState("READBACK_GOOD")); val wrong = addState(DefaultState("READBACK_MISHEARD"))
                good.onEntry { misheard = null }
                good.transition<MisheardEvent> { targetState = wrong }.onTriggered { misheard = it.event.cmd }
                wrong.transition<MisheardEvent>().onTriggered { misheard = it.event.cmd }
                wrong.transition<ReadbackCorrectEvent> { targetState = good }
            }
            // first contact
            with(addState(DefaultState("contact"))) {
                val not = addInitialState(DefaultState("NOT_CONTACTED")); val on = addState(DefaultState("ON_FREQUENCY"))
                on.onEntry { contacted = true }
                not.transition<InitialCallEvent> { targetState = on }
            }
            // one-off calls made (a memory, re-armed only by "expect … later")
            with(addState(DefaultState("calls"))) {
                val calls = addInitialState(DefaultState("CALLS"))
                calls.transition<CallMadeEvent>().onTriggered { made += it.event.call }
                calls.transition<ReArmEvent>().onTriggered { made -= it.event.call }
                calls.transition<HigherAskedEvent>().onTriggered { askedHigherAt = it.event.level }
            }
            // calls owed after an event (end of a direct, clear of weather, orbit done)
            with(addState(DefaultState("due"))) {
                val none = addInitialState(DefaultState("NOTHING_DUE")); val some = addState(DefaultState("CALL_DUE"))
                none.transition<CallDueEvent> { targetState = some }.onTriggered { due += it.event.call }
                some.transition<CallDueEvent>().onTriggered { if (it.event.call !in due) due += it.event.call }
                some.transitionOn<DueCallMadeEvent> {
                    guard = { event.call in due }
                    targetState = { if (due.size == 1) none else some }
                }.onTriggered { due -= it.event.call }
            }
            // a weather deviation the pilot asked for, until answered
            with(addState(DefaultState("deviation"))) {
                val none = addInitialState(DefaultState("DEV_NONE")); val asked = addState(DefaultState("DEV_REQUESTED"))
                none.onEntry { devRequest = null }
                none.transition<DevRequestEvent> { targetState = asked }.onTriggered { devRequest = it.event.degrees to it.event.side }
                asked.transition<DevRequestEvent>().onTriggered { devRequest = it.event.degrees to it.event.side }
                asked.transition<DevAnsweredEvent> { targetState = none }
            }
            // a level report owed once the cleared level is reached
            with(addState(DefaultState("level"))) {
                val no = addInitialState(DefaultState("LEVEL_NOT_DUE")); val yes = addState(DefaultState("LEVEL_DUE"))
                no.onEntry { levelReportDue = false }; yes.onEntry { levelReportDue = true }
                no.transition<LevelReportDueEvent> { targetState = yes }
                yes.transition<LevelReportDueEvent>()
                yes.transition<LevelReportedEvent> { targetState = no }
            }
        }

        // ---- ownership region: assigned once, transferred once ----
        with(addState(DefaultState("ownership"))) {
            val o = Owner.entries.associateWith { ow ->
                val st = when (ow) {
                    Owner.UNASSIGNED -> addInitialState(DefaultState(ow.name))
                    Owner.TRANSFERRED -> addFinalState(DefaultFinalState(ow.name))
                    else -> addState(DefaultState(ow.name))
                }
                st.onEntry { currentOwner = ow }
                st as State
            }
            o.getValue(Owner.UNASSIGNED).transitionOn<AssignEvent> {
                guard = { event.to != Owner.UNASSIGNED && event.to != Owner.TRANSFERRED }
                targetState = { o.getValue(event.to) }
            }
            for (ow in listOf(Owner.OURS, Owner.AI_APPROACH, Owner.AI_DEPARTURE))
                o.getValue(ow).transition<TransferEvent> { targetState = o.getValue(Owner.TRANSFERRED) }.onTriggered { transferredFrom = ow }
        }

        // ---- ground region: touchdown only once the flight region has landed ----
        val groundRegion = addState(DefaultState("ground"))
        with(groundRegion) {
            val g = GroundStage.entries.associateWith { gs ->
                val st = when (gs) {
                    GroundStage.AIRBORNE -> addInitialState(DefaultState(gs.name))
                    GroundStage.GONE -> addFinalState(DefaultFinalState(gs.name))
                    else -> addState(DefaultState(gs.name))
                }
                st.onEntry { currentGround = gs }
                st as State
            }
            g.getValue(GroundStage.AIRBORNE).transition<TouchdownEvent> { guard = { currentPhase == Phase.LANDED }; targetState = g.getValue(GroundStage.ROLLOUT) }
            g.getValue(GroundStage.ROLLOUT).transition<ExitReachedEvent> { targetState = g.getValue(GroundStage.TAXI_IN) }
            g.getValue(GroundStage.TAXI_IN).transition<AtStandEvent> { targetState = g.getValue(GroundStage.PARKED) }
            g.getValue(GroundStage.PARKED).transition<ShutdownEvent> { targetState = g.getValue(GroundStage.GONE) }
        }

        // ---- flight region ----
        val flightRegion = addState(DefaultState("flight"))
        with(flightRegion) {
        // the lateral modes an orbit can interrupt share a parent with a history state, so the orbit resumes the last one
        // every non-terminal phase sits under IN_FLIGHT, which owns collision / leaving the sector / TCAS RA once
        val airborne = addInitialState(DefaultState("IN_FLIGHT"))
        val nav = airborne.addInitialState(DefaultState("NAV"))
        val s = Phase.entries.associateWith { p ->
            val st = when {
                p.terminal -> addFinalState(DefaultFinalState(p.name))
                p == Phase.ON_STAR -> nav.addInitialState(DefaultState(p.name))
                p in NAV_PHASES -> nav.addState(DefaultState(p.name))
                else -> airborne.addState(DefaultState(p.name))
            }
            st.onEntry { currentPhase = p }
            st as State
        }
        fun st(p: Phase) = s.getValue(p)
        val navHistory = nav.historyState("NAV_HISTORY")

        /** Facts with no collision, sector exit or RA: those belong to IN_FLIGHT, so phase transitions leave them alone. */
        fun Facts.normal() = !collided && !outOfSector && raSense == 0

        /** A normal sensed transition to any state (sub-states included). */
        fun State.sensed0(target: State, guard: (Facts) -> Boolean, effect: (Facts) -> Unit = {}) =
            transition<Sensed> {
                this.guard = { event.facts.let { f -> f.normal() && guard(f) } }
                targetState = target
            }.onTriggered { effect(it.event.facts) }
        fun State.sensed(target: Phase, guard: (Facts) -> Boolean, effect: (Facts) -> Unit = {}) = sensed0(st(target), guard, effect)

        fun State.goAroundWhenNeeded() =
            sensed(Phase.GO_AROUND, { it.goAround != null }) { goAroundReason = it.goAround!! }

        // ATC commands that never change the phase
        fun State.accepts(vararg kinds: AtcEvent) {
            if (HeadingEvent in kinds) transition<HeadingEvent>()
            if (AltitudeEvent in kinds) transition<AltitudeEvent>()
            if (SpeedEvent in kinds) transition<SpeedEvent>()
        }
        fun State.directTo() = transition<DirectEvent> { targetState = st(Phase.DIRECT) }
            .onTriggered { fix = it.event.fix; rwy = null }
        fun State.clearedIls() = transitionOn<IlsEvent> {
            targetState = { if (event.legs.isEmpty()) st(Phase.CLEARED) else st(Phase.APPROACH_TRANSITION) }
        }.onTriggered { e -> e.event.let { rwy = it.rwy; procLegs = it.legs; procLeg = 0; missedFix = it.missed; missedInbound = it.missedInbound; missedLeft = it.missedLeft } }
        fun State.clearedVisual() = transition<VisualEvent> { targetState = st(Phase.VISUAL) }
            .onTriggered { e -> rwy = e.event.rwy; procLegs = emptyList(); procLeg = 0; fix = null; missedFix = null }
        fun State.hold() = transition<HoldEvent> { targetState = st(Phase.HOLDING) }
            .onTriggered { holdFix = it.event.fix; holdInbound = it.event.inbound; holdLeft = it.event.left; holdOutboundS = it.event.outboundS; holdMaxKt = it.event.maxKt; fix = null }
        fun State.vectors() = transition<HeadingEvent> { targetState = st(Phase.VECTORED) }
            .onTriggered { rwy = null; fix = null }
        fun State.atcGoAround() = transition<GoAroundEvent> { targetState = st(Phase.GO_AROUND) }
            .onTriggered { goAroundReason = "ATC instruction" }

        // Every airborne phase, once on the parent (the phases' own sensed transitions exclude these facts)
        with(airborne) {
            transition<Sensed> { guard = { event.facts.collided }; targetState = st(Phase.COLLIDED) }
            transition<Sensed> { guard = { !event.facts.collided && event.facts.outOfSector }; targetState = st(Phase.LEFT_SECTOR) }
            transition<Sensed> {
                guard = { event.facts.let { !it.collided && !it.outOfSector && it.raSense != 0 } && currentPhase != Phase.TCAS_RA }
                targetState = st(Phase.TCAS_RA)
            }.onTriggered { raSense = it.event.facts.raSense; beforeRa = currentPhase }
        }
        // Every lateral mode: level and speed changes, orbits, direct-to, vectors and approach clearances;
        // a mode with its own handling of one of these overrides it (a child's transition wins over its parent's)
        with(nav) {
            accepts(AltitudeEvent, SpeedEvent)
            transition<OrbitEvent> { targetState = st(Phase.ORBITING) }.onTriggered { beforeOrbit = currentPhase }
        }

        fun State.resumeStar() {
            transition<ResumeStarEvent> { targetState = st(Phase.ON_STAR) }.onTriggered { leg = it.event.leg; fix = null }
            transition<StarEvent> { targetState = st(Phase.ON_STAR) }.onTriggered { star = it.event.star; leg = it.event.leg; fix = null }
        }

        with(nav) { vectors(); directTo(); clearedIls(); clearedVisual() }
        with(st(Phase.ON_STAR)) {
            // direct to a fix further down the STAR keeps the STAR, anything else leaves it
            transition<DirectEvent> { guard = { event.starLeg != null } }.onTriggered { leg = it.event.starLeg!! }
            transition<StarEvent>().onTriggered { star = it.event.star; leg = it.event.leg }
            transition<DirectEvent> { guard = { event.starLeg == null }; targetState = st(Phase.DIRECT) }
                .onTriggered { fix = it.event.fix; rwy = null }
            // cleared for the approach via the STAR: intercepts after the last fix; "via" a transition flies the procedure
            // legs starting at a fix still ahead on the STAR: fly the STAR there first, then the procedure
            transition<IlsEvent> { guard = { event.legs.isEmpty() || onStarAhead(event.legs.first().fix) } }
                .onTriggered { e -> e.event.let { rwy = it.rwy; procLegs = it.legs; procLeg = 0; missedFix = it.missed; missedInbound = it.missedInbound; missedLeft = it.missedLeft } }
            transition<IlsEvent> { guard = { event.legs.isNotEmpty() && !onStarAhead(event.legs.first().fix) }; targetState = st(Phase.APPROACH_TRANSITION) }
                .onTriggered { e -> e.event.let { rwy = it.rwy; procLegs = it.legs; procLeg = 0; missedFix = it.missed; missedInbound = it.missedInbound; missedLeft = it.missedLeft } }
            hold()
            transition<Sensed> { guard = { event.facts.let { it.normal() && it.fixReached } && !lastLeg } }
                .onTriggered { leg++ }
            transitionOn<Sensed> {
                guard = { event.facts.let { it.normal() && it.fixReached } && lastLeg }
                // cleared: on along the procedure (or straight to the localiser); not cleared: hold at the clearance limit
                targetState = { when {
                    rwy == null -> st(Phase.HOLDING)
                    procLegs.size > 1 && procLegs.first().fix === legFix -> st(Phase.APPROACH_TRANSITION)
                    else -> st(Phase.CLEARED)
                } }
            }.onTriggered {
                if (rwy == null) {
                    holdFix = legFix
                    val prev = star.legs.getOrNull(star.legs.lastIndex - 1)?.fix
                    holdInbound = prev?.let { (legFix.pos - it.pos).bearing() } ?: 0.0; holdLeft = false; holdOutboundS = 120.0; holdMaxKt = null
                } else if (procLegs.size > 1 && procLegs.first().fix === legFix) procLeg = 1
            }
        }
        fun State.deviation() = transition<DeviationEvent> { targetState = st(Phase.DEVIATING) }.onTriggered { fix = null }
        with(st(Phase.APPROACH_TRANSITION)) {
            hold()
            transition<Sensed> { guard = { event.facts.let { it.normal() && it.fixReached } && !lastProcLeg } }
                .onTriggered { procLeg++ }
            sensed(Phase.CLEARED, { it.fixReached && lastProcLeg })
        }
        for (p in listOf(Phase.HOLDING, Phase.VECTORED, Phase.DIRECT, Phase.CLEARED)) st(p).hold()
        for (p in listOf(Phase.HOLDING, Phase.VECTORED, Phase.DIRECT, Phase.CLEARED, Phase.DEVIATING)) st(p).resumeStar()
        with(st(Phase.ORBITING)) {
            vectors(); accepts(AltitudeEvent, SpeedEvent); directTo(); clearedIls(); clearedVisual(); resumeStar(); hold()
            transition<OrbitEvent>() // a new orbit instruction while orbiting
            // done: back into the lateral mode the orbit interrupted, through the NAV history state
            transitionConditionally<Sensed> {
                direction = {
                    if (event.facts.let { it.normal() && it.orbitDone }) targetState(navHistory) else noTransition()
                }
            }
        }
        // the racetrack: entry to the fix, then outbound for its time, then inbound to the fix again
        with(st(Phase.HOLDING)) {
            val legs = HoldLeg.entries.associateWith { l ->
                (if (l == HoldLeg.ENTRY) addInitialState(DefaultState("HOLD_${l.name}")) else addState(DefaultState("HOLD_${l.name}")))
                    .also { it.onEntry { holdLeg = l } }
            }
            fun outbound(from: HoldLeg) = legs.getValue(from).sensed0(legs.getValue(HoldLeg.OUTBOUND), { it.holdFixReached }) { holdOutUntil = it.now + holdOutboundS }
            outbound(HoldLeg.ENTRY); outbound(HoldLeg.INBOUND)
            legs.getValue(HoldLeg.OUTBOUND).sensed0(legs.getValue(HoldLeg.INBOUND), { it.holdOutboundDone })
        }
        st(Phase.ON_STAR).transition<DepartEvent> { targetState = st(Phase.DEPARTING) }
        with(st(Phase.DEPARTING)) { vectors(); accepts(AltitudeEvent, SpeedEvent); directTo() }
        with(st(Phase.DEVIATING)) {
            sensed(Phase.VECTORED, { it.weatherClear })
        }
        for (p in listOf(Phase.VECTORED, Phase.DIRECT, Phase.ON_STAR)) st(p).deviation()
        st(Phase.VECTORED).accepts(HeadingEvent)
        with(st(Phase.DIRECT)) {
            sensed(Phase.VECTORED, { it.fixReached }) { fix = null }
        }
        with(st(Phase.CLEARED)) {
            // a vector while cleared keeps the clearance (vector to intercept)
            accepts(HeadingEvent)
            sensed(Phase.ESTABLISHED, { it.locCapture })
            sensed(Phase.INTERCEPTING, { !it.locCapture && it.inInterceptZone })
        }
        with(st(Phase.INTERCEPTING)) {
            transition<HeadingEvent> { targetState = st(Phase.CLEARED) }
            accepts(AltitudeEvent, SpeedEvent); directTo(); clearedIls(); clearedVisual()
            sensed(Phase.ESTABLISHED, { it.locCapture })
            sensed(Phase.CLEARED, { !it.locCapture && !it.inInterceptZone })
        }
        with(st(Phase.ESTABLISHED)) {
            vectors(); accepts(AltitudeEvent, SpeedEvent); directTo(); atcGoAround()
            transition<HandoffEvent> { targetState = st(Phase.HANDED_OFF) }
            goAroundWhenNeeded()
            sensed(Phase.ON_GLIDESLOPE, { it.goAround == null && it.gsCapture }) { onGs = true }
        }
        with(st(Phase.ON_GLIDESLOPE)) {
            vectors(); accepts(SpeedEvent); atcGoAround()
            transition<HandoffEvent> { targetState = st(Phase.HANDED_OFF) }
            goAroundWhenNeeded()
            sensed(Phase.LANDED, { it.goAround == null && it.atThreshold })
        }
        with(st(Phase.HANDED_OFF)) {
            goAroundWhenNeeded()
            sensed(Phase.LANDED, { it.goAround == null && it.atThreshold })
            transition<Sensed> {
                guard = { event.facts.let { !onGs && !it.collided && !it.outOfSector && it.raSense == 0 && it.goAround == null && it.gsCapture } }
            }.onTriggered { onGs = true }
        }
        // the crew's own path to a short final: speed only; vectors, a direct, an ILS clearance or a go-around cancel it;
        // lined up on final it flies on as on the glide path, so tower, wake, occupancy and go-around checks all apply
        with(st(Phase.VISUAL)) {
            vectors(); accepts(SpeedEvent); directTo(); clearedIls(); clearedVisual(); atcGoAround()
            goAroundWhenNeeded()
            sensed(Phase.ON_GLIDESLOPE, { it.goAround == null && it.locCapture }) { onGs = true }
        }
        with(st(Phase.GO_AROUND)) {
            vectors(); accepts(AltitudeEvent, SpeedEvent); directTo(); clearedIls(); clearedVisual(); resumeStar(); hold()
            // missed approach altitude: on to the published hold, or vectors if there is none
            transitionOn<Sensed> {
                guard = { event.facts.let { it.normal() && it.missedApproachAltReached } }
                targetState = { if (missedFix != null) st(Phase.HOLDING) else st(Phase.VECTORED) }
            }.onTriggered { holdFix = missedFix; holdInbound = missedInbound; holdLeft = missedLeft; holdOutboundS = 120.0; holdMaxKt = null }
            onEntry { onGs = false }
        }
        with(st(Phase.TCAS_RA)) {
            // clear of conflict: back to the interrupted clearance; an approach is not resumed
            transitionOn<Sensed> {
                guard = { event.facts.let { !it.collided && !it.outOfSector && it.raClear } }
                targetState = { if (beforeRa.onLocaliser || beforeRa == Phase.GO_AROUND) st(Phase.GO_AROUND) else st(beforeRa) }
            }.onTriggered { if (beforeRa.onLocaliser || beforeRa == Phase.GO_AROUND) goAroundReason = "TCAS RA"; raSense = 0 }
        }
        }
    }

    val phase: Phase get() = currentPhase

    fun process(e: Event): ProcessingResult = machine.processEventBlocking(e)
}

/** Templated reason for a command the current phase refused (the machine ignored the event). */
fun refusal(phase: Phase, cmd: Cmd): String = when {
    phase == Phase.TCAS_RA -> "TCAS RA"
    phase == Phase.HANDED_OFF -> "with tower"
    phase.terminal -> "no longer on frequency"
    cmd is Cmd.GoAround -> "not on final"
    cmd is Cmd.Handoff -> "not established"
    cmd is Cmd.Ils && phase.onLocaliser -> "already established, go around first"
    cmd is Cmd.Visual && phase.onLocaliser -> "already established, go around first"
    phase == Phase.VISUAL -> "on a visual approach"
    cmd is Cmd.ResumeStar && phase == Phase.ON_STAR -> "already on the STAR"
    cmd is Cmd.Deviation -> "deviation on the approach"
    cmd is Cmd.Orbit && phase.onLocaliser -> "orbit, established on the localiser"
    phase == Phase.ON_GLIDESLOPE -> "established on the glideslope"
    else -> "not able to comply in this phase"
}
