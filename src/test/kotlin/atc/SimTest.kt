package atc

import ru.nsk.kstatemachine.statemachine.ProcessingResult
import kotlin.random.Random
import kotlin.test.*

class SimTest {
    private val air = Airspace.load()
    private val vkl = air.fix("VKL")!!
    private val r32l = air.runway("32L")!!
    private val r32r = air.runway("32R")!!

    @Test fun parsesMultipleCommands() {
        assertEquals(listOf(Cmd.Heading(270, null), Cmd.Altitude(5000), Cmd.Speed(210)), parseCommands("h270 A50 S210"))
        assertEquals(listOf(Cmd.Heading(90, 'L'), Cmd.Altitude(12000)), parseCommands("L090 FL120"))
        assertEquals(listOf(Cmd.Direct("VKL"), Cmd.Ils("32L")), parseCommands("DCT VKL ILS 32L"))
        assertEquals(listOf(Cmd.GoAround), parseCommands("GA"))
        assertNull(parseCommands("hello"))
        assertNull(parseCommands("H400"))
    }

    @Test fun runwaysPointNorthWest() {
        assertTrue(r32l.course in 320.0..335.0, "course ${r32l.course}")
    }

    // ---- transition table, against the KStateMachine machine ----

    private fun fsm() = PlaneFsm(vkl)
    private fun PlaneFsm.drive(vararg events: ru.nsk.kstatemachine.event.Event) = events.forEach { process(it) }
    private val established = Facts(locCapture = true, inInterceptZone = true)

    @Test fun startsInbound() = assertEquals(Phase.INBOUND, fsm().phase)

    @Test fun inboundAnsweredByVectorLevelOrDirect() {
        assertEquals(Phase.VECTORED, fsm().apply { drive(HeadingEvent) }.phase)
        assertEquals(Phase.DIRECT, fsm().apply { drive(AltitudeEvent) }.phase)
        assertEquals(Phase.DIRECT, fsm().apply { drive(SpeedEvent) }.phase)
        assertEquals(Phase.CLEARED, fsm().apply { drive(IlsEvent(r32l)) }.phase)
    }

    @Test fun goAroundAndHandoffRefusedBeforeFinal() {
        val f = fsm()
        assertEquals(ProcessingResult.IGNORED, f.process(GoAroundEvent))
        assertEquals(ProcessingResult.IGNORED, f.process(HandoffEvent))
        f.drive(HeadingEvent)
        assertEquals(ProcessingResult.IGNORED, f.process(HandoffEvent))
        assertEquals("not established", refusal(f.phase, Cmd.Handoff))
    }

    @Test fun directReachesFixThenVectored() {
        val f = fsm().apply { drive(DirectEvent(vkl)) }
        assertEquals(Phase.DIRECT, f.phase)
        f.drive(Sensed(Facts()))
        assertEquals(Phase.DIRECT, f.phase)
        f.drive(Sensed(Facts(fixReached = true)))
        assertEquals(Phase.VECTORED, f.phase)
    }

    @Test fun approachSequenceToLanding() {
        val f = fsm().apply { drive(HeadingEvent, IlsEvent(r32r)) }
        assertEquals(Phase.CLEARED, f.phase)
        f.drive(HeadingEvent) // vector to intercept keeps the clearance
        assertEquals(Phase.CLEARED, f.phase)
        f.drive(Sensed(Facts(inInterceptZone = true)))
        assertEquals(Phase.INTERCEPTING, f.phase)
        f.drive(Sensed(established))
        assertEquals(Phase.ESTABLISHED, f.phase)
        f.drive(Sensed(Facts(gsCapture = true)))
        assertEquals(Phase.ON_GLIDESLOPE, f.phase)
        assertEquals(ProcessingResult.IGNORED, f.process(AltitudeEvent))
        f.drive(HandoffEvent)
        assertEquals(Phase.HANDED_OFF, f.phase)
        assertEquals(ProcessingResult.IGNORED, f.process(HeadingEvent))
        f.drive(Sensed(Facts(atThreshold = true, lowEnough = true)))
        assertEquals(Phase.LANDED, f.phase)
        assertEquals(ProcessingResult.IGNORED, f.process(HeadingEvent))
    }

    @Test fun interceptLostFallsBackToCleared() {
        val f = fsm().apply { drive(IlsEvent(r32l), Sensed(Facts(inInterceptZone = true))) }
        assertEquals(Phase.INTERCEPTING, f.phase)
        f.drive(Sensed(Facts()))
        assertEquals(Phase.CLEARED, f.phase)
    }

    @Test fun unstableOrHighAtThresholdGoesAround() {
        val f = fsm().apply { drive(IlsEvent(r32l), Sensed(established), Sensed(Facts(gsCapture = true))) }
        f.drive(Sensed(Facts(atThreshold = true, lowEnough = false)))
        assertEquals(Phase.GO_AROUND, f.phase)
        assertEquals("not stabilised", f.goAroundReason)
        f.drive(Sensed(Facts(missedApproachAltReached = true)))
        assertEquals(Phase.VECTORED, f.phase)

        val g = fsm().apply { drive(IlsEvent(r32l), Sensed(established)) }
        g.drive(Sensed(Facts(unstable = true)))
        assertEquals(Phase.GO_AROUND, g.phase)
    }

    @Test fun ilsRefusedOnceEstablished() {
        val f = fsm().apply { drive(IlsEvent(r32l), Sensed(established)) }
        assertEquals(ProcessingResult.IGNORED, f.process(IlsEvent(r32r)))
        assertEquals(Phase.ESTABLISHED, f.phase)
    }

    @Test fun leavingSectorWinsFromAnyPhase() {
        val f = fsm().apply { drive(IlsEvent(r32l), Sensed(established)) }
        f.drive(Sensed(Facts(outOfSector = true, gsCapture = true)))
        assertEquals(Phase.LEFT_SECTOR, f.phase)
    }

    // ---- physics + machine together ----

    private fun sim() = Sim(air, Random(1)).apply { nextSpawn = 1e9 }

    @Test fun planeOnFinalLands() {
        val sim = sim()
        val start = r32r.thr + unit(r32r.course + 180).let { Vec(it.x * 12, it.y * 12) }
        val p = Plane("MAS1", "Malaysian", air.types.getValue("A330"), start, 3000.0, r32r.course, 180.0, vkl)
        sim.planes += p
        assertTrue(sim.apply(p, parseCommands("H${r32r.course.toInt()} ILS 32R")!!).first.contains("cleared ILS 32R"))
        repeat(60) { sim.tick(3.0) }
        assertTrue(p.phase == Phase.ON_GLIDESLOPE, sim.renderScope(1))
        assertTrue(sim.apply(p, parseCommands("HO")!!).first.contains("Tower"))
        repeat(400) { if (!p.phase.terminal) sim.tick(3.0) }
        assertEquals(Phase.LANDED, p.phase, sim.renderScope(1))
        assertEquals(12, sim.score)
    }

    @Test fun lineStopsAtRefusedCommand() {
        val sim = sim()
        val p = Plane("AXM1", "Red Cap", air.types.getValue("A320"), Vec(0.0, -20.0), 8000.0, 0.0, 250.0, vkl)
        sim.planes += p
        val (reply, _) = sim.apply(p, parseCommands("H090 HO S200")!!)
        assertEquals("Heading 090, unable not established, AXM1", reply)
        assertEquals(250.0, p.cmdIas)
    }

    @Test fun headingTurnsLeftWhenTold() {
        val sim = sim()
        val p = Plane("AXM1", "Red Cap", air.types.getValue("A320"), Vec(0.0, -20.0), 8000.0, 0.0, 250.0, vkl)
        sim.planes += p
        sim.apply(p, parseCommands("L090")!!)
        sim.tick(3.0)
        assertEquals(351.0, p.hdg, 0.01)
    }

    @Test fun separationLossPenalisedOnce() {
        val sim = sim()
        sim.planes += Plane("A1", "x", air.types.getValue("A320"), Vec(0.0, 10.0), 8000.0, 90.0, 250.0, vkl).also { sim.apply(it, listOf(Cmd.Heading(90, null))) }
        sim.planes += Plane("A2", "x", air.types.getValue("A320"), Vec(1.0, 10.0), 8500.0, 90.0, 250.0, vkl).also { sim.apply(it, listOf(Cmd.Heading(90, null))) }
        assertTrue(sim.tick(3.0).any { it is Event.SepLoss })
        assertEquals(-5, sim.score)
        sim.tick(3.0)
        assertEquals(-5, sim.score)
    }
}
