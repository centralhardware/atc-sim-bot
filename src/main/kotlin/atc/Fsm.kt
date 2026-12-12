package atc

import ru.nsk.kstatemachine.event.Event
import ru.nsk.kstatemachine.state.*
import ru.nsk.kstatemachine.statemachine.ProcessingResult
import ru.nsk.kstatemachine.statemachine.StateMachine
import ru.nsk.kstatemachine.statemachine.createStdLibStateMachine
import ru.nsk.kstatemachine.statemachine.processEventBlocking
import ru.nsk.kstatemachine.transition.onTriggered

/** Plane phases; each is one KStateMachine state of the same name. */
enum class Phase {
    /** Just checked in, initial call not yet answered; flies its STAR towards the fix on its own. */
    INBOUND,
    /** Under ATC vectors: flies the commanded heading. */
    VECTORED,
    DIRECT,
    /** Cleared for the ILS but not yet converging on the localiser; still flies the last heading. */
    CLEARED,
    /** Cleared and converging on the localiser inside the capture zone. */
    INTERCEPTING,
    /** Localiser captured, glideslope not yet. */
    ESTABLISHED,
    ON_GLIDESLOPE,
    /** With tower: flies the approach on its own, takes no approach instructions. */
    HANDED_OFF,
    /** Climbing on runway heading to the missed-approach altitude. */
    GO_AROUND,
    LANDED,
    LEFT_SECTOR;

    val terminal get() = this == LANDED || this == LEFT_SECTOR
    val onLocaliser get() = this == ESTABLISHED || this == ON_GLIDESLOPE || this == HANDED_OFF
}

/** Geometry the sim measures each tick. */
data class Facts(
    val outOfSector: Boolean = false,
    val fixReached: Boolean = false,
    /** Converging on the cleared localiser, within the intercept zone. */
    val inInterceptZone: Boolean = false,
    val locCapture: Boolean = false,
    val gsCapture: Boolean = false,
    /** Within 3 NM and more than 500 ft above the glideslope. */
    val unstable: Boolean = false,
    val atThreshold: Boolean = false,
    /** Below 300 ft above the threshold elevation. */
    val lowEnough: Boolean = false,
    val missedApproachAltReached: Boolean = false,
)

// Machine events. Fix and runway are resolved before they reach the machine.
sealed interface AtcEvent : Event
object HeadingEvent : AtcEvent
object AltitudeEvent : AtcEvent
object SpeedEvent : AtcEvent
class DirectEvent(val fix: Fix) : AtcEvent
class IlsEvent(val rwy: Runway) : AtcEvent
object GoAroundEvent : AtcEvent
object HandoffEvent : AtcEvent
class Sensed(val facts: Facts) : Event

/** The per-plane state machine plus the data its states carry. Physics reads [phase] and these fields; it never changes them. */
class PlaneFsm(initialFix: Fix) {
    var fix: Fix? = initialFix; private set
    var rwy: Runway? = null; private set
    var onGs = false; private set
    var goAroundReason = ""; private set

    val machine: StateMachine = createStdLibStateMachine("plane") {
        val s = Phase.entries.associateWith { p ->
            if (p.terminal) addFinalState(DefaultFinalState(p.name)) as State
            else if (p == Phase.INBOUND) addInitialState(DefaultState(p.name)) else addState(DefaultState(p.name))
        }

        /** A sensed-geometry transition; leaving the sector always wins, so other guards exclude it. */
        fun State.sensed(target: Phase, guard: (Facts) -> Boolean, effect: () -> Unit = {}) =
            transition<Sensed> {
                this.guard = { !event.facts.outOfSector && guard(event.facts) }
                targetState = s.getValue(target)
            }.onTriggered { effect() }

        fun State.goAroundOn(cond: (Facts) -> Boolean, reason: String) =
            sensed(Phase.GO_AROUND, cond) { goAroundReason = reason }

        // ATC commands that never change the phase
        fun State.accepts(vararg kinds: AtcEvent) {
            if (HeadingEvent in kinds) transition<HeadingEvent>()
            if (AltitudeEvent in kinds) transition<AltitudeEvent>()
            if (SpeedEvent in kinds) transition<SpeedEvent>()
        }
        fun State.directTo() = transition<DirectEvent> { targetState = s.getValue(Phase.DIRECT) }
            .onTriggered { fix = (it.event as DirectEvent).fix; rwy = null }
        fun State.clearedIls() = transition<IlsEvent> { targetState = s.getValue(Phase.CLEARED) }
            .onTriggered { rwy = (it.event as IlsEvent).rwy }
        fun State.vectors() = transition<HeadingEvent> { targetState = s.getValue(Phase.VECTORED) }
            .onTriggered { rwy = null; fix = null }

        for ((p, st) in s) if (!p.terminal) st.transition<Sensed> {
            guard = { event.facts.outOfSector }
            targetState = s.getValue(Phase.LEFT_SECTOR)
        }

        with(s.getValue(Phase.INBOUND)) {
            vectors(); directTo(); clearedIls()
            // a level or speed instruction answers the call; the plane keeps flying its STAR
            transition<AltitudeEvent> { targetState = s.getValue(Phase.DIRECT) }
            transition<SpeedEvent> { targetState = s.getValue(Phase.DIRECT) }
        }
        with(s.getValue(Phase.VECTORED)) { accepts(HeadingEvent, AltitudeEvent, SpeedEvent); directTo(); clearedIls() }
        with(s.getValue(Phase.DIRECT)) {
            vectors(); accepts(AltitudeEvent, SpeedEvent); directTo(); clearedIls()
            sensed(Phase.VECTORED, { it.fixReached }) { fix = null }
        }
        with(s.getValue(Phase.CLEARED)) {
            // a vector while cleared keeps the clearance (vector to intercept)
            accepts(HeadingEvent, AltitudeEvent, SpeedEvent); directTo(); clearedIls()
            sensed(Phase.ESTABLISHED, { it.locCapture })
            sensed(Phase.INTERCEPTING, { !it.locCapture && it.inInterceptZone })
        }
        with(s.getValue(Phase.INTERCEPTING)) {
            transition<HeadingEvent> { targetState = s.getValue(Phase.CLEARED) }
            accepts(AltitudeEvent, SpeedEvent); directTo(); clearedIls()
            sensed(Phase.ESTABLISHED, { it.locCapture })
            sensed(Phase.CLEARED, { !it.locCapture && !it.inInterceptZone })
        }
        with(s.getValue(Phase.ESTABLISHED)) {
            vectors(); accepts(AltitudeEvent, SpeedEvent); directTo()
            transition<GoAroundEvent> { targetState = s.getValue(Phase.GO_AROUND) }.onTriggered { goAroundReason = "ATC instruction" }
            transition<HandoffEvent> { targetState = s.getValue(Phase.HANDED_OFF) }.onTriggered { onGs = false }
            goAroundOn({ it.atThreshold }, "not stabilised")
            goAroundOn({ !it.atThreshold && it.unstable }, "unstable, too high")
            sensed(Phase.ON_GLIDESLOPE, { !it.atThreshold && !it.unstable && it.gsCapture }) { onGs = true }
        }
        with(s.getValue(Phase.ON_GLIDESLOPE)) {
            vectors(); accepts(SpeedEvent)
            transition<GoAroundEvent> { targetState = s.getValue(Phase.GO_AROUND) }.onTriggered { goAroundReason = "ATC instruction" }
            transition<HandoffEvent> { targetState = s.getValue(Phase.HANDED_OFF) }
            sensed(Phase.LANDED, { it.atThreshold && it.lowEnough })
            goAroundOn({ it.atThreshold && !it.lowEnough }, "not stabilised")
            goAroundOn({ !it.atThreshold && it.unstable }, "unstable, too high")
        }
        with(s.getValue(Phase.HANDED_OFF)) {
            sensed(Phase.LANDED, { it.atThreshold && it.lowEnough && onGs })
            goAroundOn({ it.atThreshold && !(it.lowEnough && onGs) }, "not stabilised")
            goAroundOn({ !it.atThreshold && it.unstable }, "unstable, too high")
            transition<Sensed> { guard = { !onGs && !event.facts.outOfSector && !event.facts.atThreshold && !event.facts.unstable && event.facts.gsCapture } }
                .onTriggered { onGs = true }
        }
        with(s.getValue(Phase.GO_AROUND)) {
            vectors(); accepts(AltitudeEvent, SpeedEvent); directTo(); clearedIls()
            sensed(Phase.VECTORED, { it.missedApproachAltReached })
        }
        s.getValue(Phase.GO_AROUND).onEntry { onGs = false }
    }

    val phase: Phase
        get() = machine.activeStates().firstNotNullOfOrNull { st -> Phase.entries.firstOrNull { it.name == st.name } } ?: Phase.INBOUND

    fun process(e: Event): ProcessingResult = machine.processEventBlocking(e)
}

/** Templated reason for a command the current phase refused (the machine ignored the event). */
fun refusal(phase: Phase, cmd: Cmd): String = when {
    phase == Phase.HANDED_OFF -> "with tower"
    phase.terminal -> "no longer on frequency"
    cmd is Cmd.GoAround -> "not on final"
    cmd is Cmd.Handoff -> "not established"
    cmd is Cmd.Ils && phase.onLocaliser -> "already established, go around first"
    phase == Phase.ON_GLIDESLOPE -> "established on the glideslope"
    else -> "not able to comply in this phase"
}
