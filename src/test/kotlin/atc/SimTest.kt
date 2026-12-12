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
        f.drive(Sensed(Facts(atThreshold = true)))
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
        f.drive(Sensed(Facts(atThreshold = true, goAround = "not stabilised")))
        assertEquals(Phase.GO_AROUND, f.phase)
        assertEquals("not stabilised", f.goAroundReason)
        f.drive(Sensed(Facts(missedApproachAltReached = true)))
        assertEquals(Phase.VECTORED, f.phase)

        val g = fsm().apply { drive(IlsEvent(r32l), Sensed(established)) }
        g.drive(Sensed(Facts(goAround = "unstable, too high")))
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

    private fun sim() = Sim(air, Random(1)).apply { nextSpawn = 1e9; windKt = 0.0; windDrifts = false }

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

    // ---- collision, TCAS, wake, runway occupancy, wind ----

    private fun plane(sim: Sim, cs: String, pos: Vec, alt: Double, hdg: Double, type: String = "A320", ias: Double = 250.0) =
        Plane(cs, "x", air.types.getValue(type), pos, alt, hdg, ias, vkl).also {
            sim.planes += it; sim.apply(it, listOf(Cmd.Heading(hdg.roundToIntHdg(), null)))
        }
    private fun Double.roundToIntHdg() = kotlin.math.round(this).toInt().let { if (it == 0) 360 else it }

    @Test fun collisionEndsTheGame() {
        val sim = sim()
        val a = plane(sim, "A1", Vec(0.0, 10.0), 5000.0, 90.0)
        val b = plane(sim, "B1", Vec(0.05, 10.0), 5050.0, 90.0)
        val ev = sim.tick(0.1)
        assertTrue(ev.any { it is Event.Collision })
        assertNotNull(sim.gameOver)
        assertEquals(Phase.COLLIDED, a.phase); assertEquals(Phase.COLLIDED, b.phase)
    }

    @Test fun tcasGivesCoordinatedOppositeSensesThenReturnsToAtc() {
        val sim = sim()
        // head-on, 3 NM apart (~22 s to CPA at 250 kt each), 300 ft apart
        val hi = plane(sim, "HI1", Vec(0.0, 10.0), 6300.0, 90.0)
        val lo = plane(sim, "LO1", Vec(3.0, 10.0), 6000.0, 270.0)
        sim.tick(1.0)
        assertEquals(Phase.TCAS_RA, hi.phase); assertEquals(Phase.TCAS_RA, lo.phase)
        assertEquals(1, hi.fsm.raSense); assertEquals(-1, lo.fsm.raSense)
        assertTrue(sim.apply(hi, parseCommands("A50")!!).first.contains("unable TCAS RA", ignoreCase = true))
        repeat(40) { sim.tick(1.0) }
        assertEquals(Phase.VECTORED, hi.phase); assertEquals(Phase.VECTORED, lo.phase)
        assertTrue(hi.alt > 6300 && lo.alt < 6000, "hi ${hi.alt} lo ${lo.alt}")
        assertNull(sim.gameOver)
    }

    @Test fun tcasRaOnFinalEndsInGoAround() {
        val f = fsm().apply { drive(IlsEvent(r32l), Sensed(established)) }
        f.drive(Sensed(Facts(raSense = 1)))
        assertEquals(Phase.TCAS_RA, f.phase)
        f.drive(Sensed(Facts(raClear = true)))
        assertEquals(Phase.GO_AROUND, f.phase)
        assertEquals("TCAS RA", f.goAroundReason)
    }

    @Test fun wakeSpacingByCategory() {
        val sim = sim()
        val heavy = air.types.getValue("A330"); val medium = air.types.getValue("A320")
        assertEquals(4.0, sim.wakeSpacing(heavy, heavy))
        assertEquals(5.0, sim.wakeSpacing(heavy, medium))
        assertEquals(3.0, sim.wakeSpacing(medium, heavy))
        assertEquals(3.0, sim.wakeSpacing(medium, medium))
    }

    private fun onFinal(sim: Sim, cs: String, nm: Double, type: String): Plane {
        val pos = r32r.thr + unit(r32r.course + 180).let { Vec(it.x * nm, it.y * nm) }
        val p = Plane(cs, "x", air.types.getValue(type), pos, r32r.elevationFt + nm * GS_FT_PER_NM, r32r.course, 160.0, vkl)
        sim.planes += p
        sim.apply(p, parseCommands("H${r32r.course.toInt()} ILS 32R")!!)
        p.fsm.process(Sensed(Facts(locCapture = true)))
        p.fsm.process(Sensed(Facts(gsCapture = true)))
        return p
    }

    @Test fun wakeViolationPenalisedAndTooCloseGoesAround() {
        val sim = sim()
        onFinal(sim, "HVY1", 3.0, "A330")
        val med = onFinal(sim, "MED1", 6.1, "A320") // 3.1 NM behind a heavy, needs 5
        val ev = sim.tick(1.0)
        assertTrue(ev.any { it is Event.Wake })
        assertEquals(Phase.GO_AROUND, med.phase)
        assertEquals("wake turbulence", med.fsm.goAroundReason)
        assertEquals(-3 - 5, sim.score)
    }

    @Test fun landingOnOccupiedRunwayGoesAround() {
        val sim = sim()
        val first = onFinal(sim, "AXM1", 0.2, "A320")
        repeat(10) { if (!first.phase.terminal) sim.tick(1.0) }
        assertEquals(Phase.LANDED, first.phase)
        assertTrue(sim.runwayBusy(r32r))
        val second = onFinal(sim, "AXM2", 0.9, "A320")
        sim.tick(1.0)
        assertEquals(Phase.GO_AROUND, second.phase)
        assertEquals("runway occupied", second.fsm.goAroundReason)
        sim.simTime += RUNWAY_OCCUPANCY_S
        assertFalse(sim.runwayBusy(r32r))
    }

    @Test fun windDriftsTheTrack() {
        val sim = sim().apply { windFrom = 270.0; windKt = 20.0 } // wind from the west pushes east
        val p = plane(sim, "AXM1", Vec(0.0, -20.0), 8000.0, 360.0)
        repeat(60) { sim.tick(1.0) }
        assertTrue(p.pos.x > 0.25, "drifted ${p.pos.x}")
        assertEquals(360.0, p.hdg, 0.01) // heading unchanged, track drifts
        val gsHead = sim().apply { windFrom = 360.0; windKt = 20.0 }.let { s -> plane(s, "B1", Vec(0.0, -20.0), 8000.0, 360.0).also { s.tick(1.0) } }
        val gsCalm = sim().let { s -> plane(s, "B2", Vec(0.0, -20.0), 8000.0, 360.0).also { s.tick(1.0) } }
        assertTrue(gsHead.vel.len() < gsCalm.vel.len()) // headwind slows the groundspeed
    }
}
