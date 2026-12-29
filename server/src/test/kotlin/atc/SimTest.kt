package atc

import kotlin.math.abs
import ru.nsk.kstatemachine.statemachine.ProcessingResult
import kotlin.random.Random
import kotlin.test.*

class SimTest {
    private val air = Airspace.load()
    private val vkl = air.fix("VKL")!!
    private val star = air.stars.first { it.name == "GUPTA 3J" }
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

    private fun fsm() = PlaneFsm(star)
    private fun PlaneFsm.drive(vararg events: ru.nsk.kstatemachine.event.Event) = events.forEach { process(it) }
    private val established = Facts(locCapture = true, inInterceptZone = true)

    @Test fun startsOnStar() = assertEquals(Phase.ON_STAR, fsm().phase)

    @Test fun starPhaseTransitions() {
        assertEquals(Phase.VECTORED, fsm().apply { drive(HeadingEvent) }.phase)
        assertEquals(Phase.ON_STAR, fsm().apply { drive(AltitudeEvent, SpeedEvent) }.phase)
        assertEquals(Phase.DIRECT, fsm().apply { drive(DirectEvent(vkl)) }.phase)
        // direct to a fix further down the STAR stays on it
        fsm().apply { drive(DirectEvent(star.legs[2].fix, 2)) }.let { assertEquals(Phase.ON_STAR, it.phase); assertEquals(2, it.leg) }
        // cleared via the STAR: stays on it, then turns onto the approach after the last fix
        val f = fsm().apply { drive(IlsEvent(r32r)) }
        assertEquals(Phase.ON_STAR, f.phase)
        repeat(star.legs.size - 1) { f.drive(Sensed(Facts(fixReached = true))) }
        assertEquals(Phase.ON_STAR, f.phase); assertTrue(f.lastLeg)
        f.drive(Sensed(Facts(fixReached = true)))
        assertEquals(Phase.CLEARED, f.phase)
        // end of the STAR without a clearance: holds at the clearance limit
        val g = fsm()
        repeat(star.legs.size) { g.drive(Sensed(Facts(fixReached = true))) }
        assertEquals(Phase.HOLDING, g.phase); assertSame(star.legs.last().fix, g.holdFix)
        // resume
        g.drive(ResumeStarEvent(1))
        assertEquals(Phase.ON_STAR, g.phase); assertEquals(1, g.leg)
        assertEquals(ProcessingResult.IGNORED, g.process(ResumeStarEvent(1)))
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
        val f = fsm().apply { drive(HeadingEvent, IlsEvent(r32l), Sensed(Facts(inInterceptZone = true))) }
        assertEquals(Phase.INTERCEPTING, f.phase)
        f.drive(Sensed(Facts()))
        assertEquals(Phase.CLEARED, f.phase)
    }

    @Test fun unstableOrHighAtThresholdGoesAround() {
        val f = fsm().apply { drive(HeadingEvent, IlsEvent(r32l), Sensed(established), Sensed(Facts(gsCapture = true))) }
        f.drive(Sensed(Facts(atThreshold = true, goAround = "not stabilised")))
        assertEquals(Phase.GO_AROUND, f.phase)
        assertEquals("not stabilised", f.goAroundReason)
        f.drive(Sensed(Facts(missedApproachAltReached = true)))
        assertEquals(Phase.VECTORED, f.phase)

        val g = fsm().apply { drive(HeadingEvent, IlsEvent(r32l), Sensed(established)) }
        g.drive(Sensed(Facts(goAround = "unstable, too high")))
        assertEquals(Phase.GO_AROUND, g.phase)
    }

    @Test fun ilsRefusedOnceEstablished() {
        val f = fsm().apply { drive(HeadingEvent, IlsEvent(r32l), Sensed(established)) }
        assertEquals(ProcessingResult.IGNORED, f.process(IlsEvent(r32r)))
        assertEquals(Phase.ESTABLISHED, f.phase)
    }

    @Test fun leavingSectorWinsFromAnyPhase() {
        val f = fsm().apply { drive(HeadingEvent, IlsEvent(r32l), Sensed(established)) }
        f.drive(Sensed(Facts(outOfSector = true, gsCapture = true)))
        assertEquals(Phase.LEFT_SECTOR, f.phase)
    }

    // ---- physics + machine together ----

    private fun sim() = Sim(air, Random(1)).apply { nextSpawn = 1e9; windKt = 0.0; windDrifts = false; weatherEnabled = false; readbackErrorRate = 0.0; pilotCalls = false }

    @Test fun planeOnFinalLands() {
        val sim = sim()
        val start = r32r.thr + unit(r32r.course + 180).let { Vec(it.x * 12, it.y * 12) }
        val p = Plane("MAS1", "Malaysian", air.types.getValue("A330"), start, 3000.0, r32r.course, 180.0, star)
        sim.planes += p
        assertTrue(sim.apply(p, parseCommands("H${r32r.course.toInt()} ILS 32R")!!).first.contains("cleared ILS approach runway tree two right"))
        repeat(60) { sim.tick(3.0) }
        assertTrue(p.phase == Phase.ON_GLIDESLOPE, sim.renderScope(1))
        assertTrue(sim.apply(p, parseCommands("HO")!!).first.contains("Tower"))
        repeat(400) { if (!p.phase.terminal) sim.tick(3.0) }
        assertEquals(Phase.LANDED, p.phase, sim.renderScope(1))
        assertEquals(12, sim.scoreEvents.filter { it.reason == "landed" || it.reason == "handoff" }.sumOf { it.delta }, "landing and handoff; the debrief items come on top")
    }

    @Test fun lineStopsAtRefusedCommand() {
        val sim = sim()
        val p = Plane("AXM1", "Red Cap", air.types.getValue("A320"), Vec(0.0, -20.0), 8000.0, 0.0, 250.0, star)
        sim.planes += p
        val (reply, _) = sim.apply(p, parseCommands("H090 HO S200")!!)
        assertEquals("Heading zero niner zero, unable not established, Red Cap one", reply)
        assertEquals(250.0, p.cmdIas)
    }

    @Test fun headingTurnsLeftWhenTold() {
        val sim = sim()
        val p = Plane("AXM1", "Red Cap", air.types.getValue("A320"), Vec(0.0, -20.0), 8000.0, 0.0, 250.0, star)
        sim.planes += p
        sim.apply(p, parseCommands("L090")!!)
        sim.tick(3.0)
        assertEquals(351.0, p.hdg, 0.01)
    }

    @Test fun separationLossPenalisedOnce() {
        val sim = sim()
        sim.planes += Plane("A1", "x", air.types.getValue("A320"), Vec(0.0, 10.0), 8000.0, 90.0, 250.0, star).also { sim.apply(it, listOf(Cmd.Heading(90, null))) }
        sim.planes += Plane("A2", "x", air.types.getValue("A320"), Vec(1.0, 10.0), 8500.0, 90.0, 250.0, star).also { sim.apply(it, listOf(Cmd.Heading(90, null))) }
        assertTrue(sim.tick(3.0).any { it is Event.SepLoss })
        assertEquals(-5, sim.score)
        sim.tick(3.0)
        assertEquals(-5, sim.score)
    }

    // ---- collision, TCAS, wake, runway occupancy, wind ----

    private fun plane(sim: Sim, cs: String, pos: Vec, alt: Double, hdg: Double, type: String = "A320", ias: Double = 250.0) =
        Plane(cs, "x", air.types.getValue(type), pos, alt, hdg, ias, star).also {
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
        val f = fsm().apply { drive(HeadingEvent, IlsEvent(r32l), Sensed(established)) }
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
        val p = Plane(cs, "x", air.types.getValue(type), pos, r32r.elevationFt + nm * GS_FT_PER_NM, r32r.course, 160.0, star)
        sim.planes += p
        sim.apply(p, parseCommands("H${r32r.course.toInt()} ILS 32R")!!)
        p.fsm.process(Sensed(Facts(locCapture = true)))
        p.fsm.process(Sensed(Facts(gsCapture = true)))
        return p
    }

    @Test fun aLandingIsDebriefed() {
        val sim = sim()
        val p = onFinal(sim, "MAS90", 8.0, "A320")
        // eight speed changes: two over the instruction budget
        repeat(8) { sim.apply(p, parseCommands(if (it % 2 == 0) "S170" else "S180")!!) }
        var t = 0
        while (!p.phase.terminal && t < 600) { sim.tick(1.0); t++ }
        assertEquals(Phase.LANDED, p.phase)
        val mine = sim.scoreEvents.filter { p.callsign in it.cs }.associate { it.reason to it.delta }
        assertEquals(-(8 + 1 - INSTRUCTION_BUDGET).coerceAtMost(5), mine["workload"], mine.toString())  // the ILS clearance counts too
        assertEquals(2, mine["descent"], "no level-off on the glide path: $mine")
        assertTrue("efficiency" in mine, "track miles scored: $mine")
        assertTrue(p.stats.trackNm in 7.0..9.0, "flew ${p.stats.trackNm} NM")
    }

    @Test fun towerSendsACatchingUpFollowerAround() {
        val sim = sim()
        val lead = onFinal(sim, "MAS91", 4.0, "A320")
        val follow = onFinal(sim, "MAS92", 7.5, "A320")
        sim.apply(lead, parseCommands("HO")!!); sim.apply(follow, parseCommands("HO")!!)
        var t = 0
        while (follow.phase == Phase.HANDED_OFF && t < 300) { sim.tick(1.0); t++ }
        assertEquals(Phase.GO_AROUND, follow.phase, "after $t s; lead ${lead.phase}")
        assertTrue("tower" in follow.fsm.goAroundReason, follow.fsm.goAroundReason)
        assertTrue(sim.scoreEvents.none { it.reason == "sep_loss" }, "sent around before separation was lost: ${sim.scoreEvents}")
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
        // occupied until the rollout turns off onto a taxiway: about a minute
        var t = 0
        while (sim.runwayBusy(r32r) && t < 300) { sim.tick(1.0); t++ }
        assertFalse(sim.runwayBusy(r32r))
        assertTrue(t in 25..150, "vacated after $t s")
    }

    @Test fun anArrivalContinuesBehindOneTurningOffTheRunway() {
        val sim = sim()
        val first = onFinal(sim, "AXM1", 0.2, "A320")
        var t = 0
        while (first.ground?.stage != GroundStage.TAXI_IN && t < 120) { sim.tick(1.0); t++ }
        assertTrue(sim.runwayBusy(r32r), "still on the exit")
        val second = onFinal(sim, "AXM2", 0.9, "A320")
        sim.tick(1.0)
        assertNotEquals(Phase.GO_AROUND, second.phase)
        assertTrue(sim.runwayBusy(r32r))
        // but not down to the threshold with the runway still occupied
        sim.planes -= second
        val third = onFinal(sim, "AXM3", 0.4, "A320")
        sim.tick(1.0)
        assertEquals(Phase.GO_AROUND, third.phase)
        assertEquals("runway occupied", third.fsm.goAroundReason)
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

    // ---- STAR flying, pilot calls, phraseology ----

    @Test fun planeFliesItsStarWithConstraints() {
        val sim = sim()
        val p = Plane("MAS9", "Malaysian", air.types.getValue("A330"), star.entry.pos, 15000.0, 180.0, 280.0, star)
        sim.planes += p
        var minAlt = p.alt
        p.viaStar = true; p.viaStarInit = true
        repeat(2000) { if (p.phase == Phase.ON_STAR) { sim.tick(1.0); minAlt = minOf(minAlt, p.alt) } }
        assertEquals(Phase.HOLDING, p.phase, sim.renderScope(1)) // end of STAR, no clearance: holds at the limit
        // descended via the STAR towards its last altitude constraint
        val lastAlt = star.legs.mapNotNull { it.altFt }.last()
        assertTrue(minAlt < lastAlt + 500, "min $minAlt")
        // speed constraints are flown when the STAR has any (the real 3J STARs publish none)
        star.legs.mapNotNull { it.speedKt }.lastOrNull()?.let { assertTrue(p.ias < it + 10, "ias ${p.ias}") }
    }

    @Test fun clearedViaStarLandsOnItsOwn() {
        val sim = sim()
        val p = Plane("MAS8", "Malaysian", air.types.getValue("A330"), star.entry.pos, 12000.0, 180.0, 280.0, star)
        sim.planes += p
        sim.apply(p, parseCommands("ILS 32R")!!)
        repeat(3000) { if (!p.phase.terminal) sim.tick(1.0) }
        assertEquals(Phase.LANDED, p.phase, sim.renderScope(1))
    }

    @Test fun icaoPhraseology() {
        assertEquals("heading two seven zero", Phrase.heading(270.0))
        assertEquals("flight level one two zero", Phrase.level(12000.0))
        assertEquals("tree thousand five hundred feet", Phrase.level(3500.0))
        assertEquals("runway tree two left", Phrase.runway("32L"))
        assertEquals("two one zero knots", Phrase.speed(210.0))
        val p = Plane("MAS123", "Malaysian", air.types.getValue("A330"), star.entry.pos, 15000.0, 180.0, 280.0, star)
        assertEquals("Malaysian one two tree", Phrase.callsign(p))
        val call = sim().initialCall(p, "Bravo")
        assertTrue(call.startsWith("Kuala Lumpur Approach, Malaysian one two tree, flight level one five zero, GUPTA tree Juliett arrival"), call)
    }

    @Test fun fullPhraseInput() {
        assertEquals(listOf(Cmd.Heading(270, 'L'), Cmd.Altitude(4000)), parseLine("turn left heading two seven zero, descend four thousand feet", air))
        assertEquals(listOf(Cmd.Altitude(12000), Cmd.Speed(210)), parseLine("descend and maintain flight level one two zero, reduce speed two one zero knots", air))
        assertEquals(listOf(Cmd.Ils("32L")), parseLine("cleared ILS approach runway tree two left", air))
        assertEquals(listOf(Cmd.Direct("VKL"), Cmd.ResumeStar), parseLine("proceed direct VKL then resume STAR", air))
        assertEquals(listOf(Cmd.Altitude(3500)), parseLine("descend tree thousand five hundred feet", air))
        assertEquals("MAS123" to "heading 270", splitCallsign("Malaysian one two three, heading two seven zero", air))
        assertNull(parseLine("good morning", air))
    }

    @Test fun pilotCallsWhenLeftIdle() {
        val sim = sim().apply { pilotCalls = true }
        val p = plane(sim, "AXM5", Vec(0.0, -20.0), 8000.0, 360.0)
        p.askedDescent = true
        sim.apply(p, parseCommands("A80")!!) // level and holding 8000: no descent of its own, so it asks for lower
        val calls = mutableListOf<String>()
        repeat(400) { sim.tick(1.0).filterIsInstance<Event.PilotCall>().forEach { calls += it.text } }
        assertTrue(calls.any { it.contains("request further descent") }, calls.toString())
        sim.apply(p, parseCommands("A50")!!)
        repeat(120) { sim.tick(1.0).filterIsInstance<Event.PilotCall>().forEach { calls += it.text } }
        assertTrue(calls.any { it.contains("maintaining five thousand feet") }, calls.toString())
    }

    @Test fun readbackErrorFliesTheWrongValue() {
        val sim = sim().apply { readbackErrorRate = 1.0 }
        val p = plane(sim, "AXM6", Vec(0.0, -20.0), 8000.0, 360.0)
        val (reply, _) = sim.apply(p, parseCommands("H270")!!)
        assertTrue(p.cmdHdg == 260.0 || p.cmdHdg == 280.0)
        assertFalse(reply.contains("two seven zero"), reply)
    }

    // ---- parser regressions ----

    @Test fun typoVerbAndBareLevelIsNotASpeed() {
        val (cs, rest) = splitCallsign("Red Cap two tree seven six, decent 200", air)!!
        assertEquals("AXM2376", cs)
        assertEquals(listOf(Cmd.Altitude(20000)), parseLine(rest, air))
        assertEquals(listOf(Cmd.Altitude(5000)), parseLine("clime 50", air))
        assertEquals(listOf(Cmd.Altitude(8000)), parseLine("desend 8000 feet", air))
        assertEquals("descend", canonicalWord("decent"))
        assertEquals("left", canonicalWord("left"))
    }

    @Test fun informationRequests() {
        assertEquals(listOf(Cmd.Report(ReportKind.LEVEL)), parseLine("report height", air))
        assertEquals(listOf(Cmd.Report(ReportKind.HEADING)), parseLine("say heading", air))
        assertEquals(listOf(Cmd.Report(ReportKind.SPEED)), parseLine("?S", air))
        val sim = sim()
        val p = plane(sim, "THA350", Vec(0.0, -20.0), 12000.0, 360.0)
        sim.apply(p, parseCommands("FL80")!!)
        sim.tick(1.0)
        val (reply, _) = sim.apply(p, parseLine("report height", air)!!)
        assertTrue(reply.startsWith("x tree five zero, passing flight level one"), reply)
        assertTrue(reply.contains("descending eight thousand feet"), reply)
    }

    @Test fun expectApproach() {
        assertEquals(listOf(Cmd.Expect("32L")), parseCommands("EXP 32L"))
        assertEquals(listOf(Cmd.Expect("32L")), parseCommands("EXP ILS 32L"))
        assertEquals(listOf(Cmd.Expect("32L")), parseLine("expect ILS approach runway 32L", air))
        assertEquals(listOf(Cmd.Expect("32R")), parseLine("expect vectors ILS 32R", air))
        assertEquals(listOf(Cmd.Expect("32R")), parseLine("expect runway three two right", air))
        val sim = sim()
        val p = plane(sim, "THA350", Vec(0.0, -20.0), 8000.0, 360.0)
        val (reply, _) = sim.apply(p, listOf(Cmd.Expect("32L")))
        assertTrue(reply.startsWith("Expect ILS approach runway tree two left"), reply)
        assertEquals("32L", p.expectedRunway)
        assertTrue(sim.apply(p, listOf(Cmd.Expect("14L"))).first.contains("unable", ignoreCase = true))
    }

    @Test fun starNeverShowsAClimb() {
        val sim = sim()
        repeat(6) { sim.spawn() }
        repeat(120) {
            sim.tick(1.0)
            for (p in sim.planes.filter { it.phase == Phase.ON_STAR && !it.altAssigned })
                assertTrue(p.cmdAlt <= p.alt + 1, "${p.callsign} cleared ${p.cmdAlt} above ${p.alt}")
        }
    }

    @Test fun ilsClearanceFarAboveTheGlidePath() {
        val sim = sim()
        val r = air.runway("32R")!!
        val u = unit(r.course)
        // 10 NM final at 13000 ft (glide path ~3200 ft): unable
        val close = plane(sim, "THA350", Vec(r.thr.x - u.x * 10, r.thr.y - u.y * 10), 13000.0, r.course)
        sim.apply(close, parseCommands("H320")!!)
        assertTrue(sim.apply(close, parseCommands("ILS32R")!!).first.contains("unable too high", ignoreCase = true), "close")
        // 25 NM out at 11000 ft (~8000 ft on the glide path... 3000 ft high): accept, ask for descent
        val far = plane(sim, "THA351", Vec(r.thr.x - u.x * 25, r.thr.y - u.y * 25), 11000.0, r.course)
        sim.apply(far, parseCommands("H320")!!)
        assertTrue(sim.apply(far, parseCommands("ILS32R")!!).first.contains("request descent"), "far")
    }

    @Test fun chainedDirect() {
        assertEquals(listOf(Cmd.Direct("PUGER", listOf("KADKU")), Cmd.Altitude(5000)), parseCommands("DCT PUGER KADKU A50"))
        assertEquals(listOf(Cmd.Direct("PUGER", listOf("KADKU")), Cmd.Altitude(12000)), parseCommands("DCT PUGER KADKU FL120"))
        assertEquals(listOf(Cmd.Direct("PUGER", listOf("KADKU"))), parseLine("proceed direct PUGER then KADKU", air))
        val sim = sim()
        val f1 = air.fix("KK892")!!
        val p = plane(sim, "THA350", Vec(f1.pos.x, f1.pos.y - 8), 8000.0, 360.0)
        val reply = sim.apply(p, parseCommands("DCT KK892 KARBO")!!).first
        assertTrue(reply.startsWith("Direct KK eight niner two then KARBO"), reply)
        // flies KK892, then KARBO; KARBO is the end of its STAR, so it rejoins the STAR there
        var sawSecond = false
        repeat(400) { sim.tick(1.0); if (p.phase == Phase.DIRECT && p.fsm.fix?.name == "KARBO") sawSecond = true }
        assertTrue(sawSecond || p.phase == Phase.ON_STAR || p.phase == Phase.HOLDING, "${p.phase}")
        // a direct off the STAR with no further routing ends in "request further routing"
        val q = plane(sim, "THA351", Vec(f1.pos.x + 20, f1.pos.y - 3), 8000.0, 270.0)
        sim.pilotCalls = true
        sim.apply(q, parseCommands("DCT KK892")!!)
        val calls = mutableListOf<String>()
        repeat(400) { sim.tick(1.0).filterIsInstance<Event.PilotCall>().filter { it.plane === q }.forEach { calls += it.text } }
        assertTrue(calls.any { "request further routing" in it }, calls.toString())
    }

    @Test fun anUnknownFixIsRefused() {
        val sim = sim()
        val f1 = air.fix("PUGER")!!
        val p = plane(sim, "THA360", Vec(f1.pos.x + 10, f1.pos.y), 8000.0, 270.0)
        for (cmds in listOf(listOf(Cmd.Direct("NOSUCH")), listOf(Cmd.Direct("PUGER", listOf("NOSUCH"))),
            parseCommands("DCT NOSUCH"), parseCommands("DCT PUGER NOSUCH"))) {
            val reply = sim.apply(p, cmds ?: continue).first
            assertTrue("unknown fix NOSUCH" in reply, reply)
            assertTrue(p.phase != Phase.DIRECT, "${p.phase}")
        }
    }

    @Test fun weatherDeviation() {
        assertEquals(listOf(Cmd.Deviation(true)), parseCommands("DEV OK"))
        assertEquals(listOf(Cmd.Deviation(true, 20, 'L')), parseCommands("DEV OK L20"))
        assertEquals(listOf(Cmd.Deviation(false)), parseCommands("DEV NO"))
        assertEquals(listOf(Cmd.Deviation(true, 20, 'L')), parseLine("deviation approved up to 20 degrees left", air))
        assertEquals(listOf(Cmd.Deviation(false)), parseLine("unable deviation", air))

        val sim = sim().apply { pilotCalls = true }
        val p = plane(sim, "THA350", Vec(0.0, -40.0), 9000.0, 360.0)
        // a cell 15 NM ahead, a bit right of track: the pilot asks to go left
        sim.weather += WeatherCell(Vec(1.0, -25.0), 5.0, List(10) { 1.0 })
        val calls = mutableListOf<String>()
        repeat(5) { sim.tick(1.0).filterIsInstance<Event.PilotCall>().forEach { calls += it.text } }
        assertTrue(calls.any { "request deviation" in it && "left" in it }, calls.toString())
        val reply = sim.apply(p, parseCommands("DEV OK")!!).first
        assertTrue(reply.startsWith("Deviating"), reply)
        assertEquals(Phase.DEVIATING, p.phase)
        repeat(30) { sim.tick(1.0) }
        assertTrue(p.hdg in 300.0..350.0, "heading ${p.hdg}")
        // clear of the cell within 3 minutes: holds the heading and says so
        repeat(200) { sim.tick(1.0).filterIsInstance<Event.PilotCall>().forEach { calls += it.text } }
        assertEquals(Phase.VECTORED, p.phase)
        assertTrue(calls.any { "clear of weather" in it }, calls.toString())
    }

    @Test fun aBareApprovalAnswersThePendingRequest() {
        for (t in listOf("approved", "approved as requested")) assertEquals(listOf(Cmd.Approve), parseLine(t, air), t)
        assertEquals(listOf(Cmd.Deviation(true)), parseLine("deviation approved", air))
        assertEquals(listOf(Cmd.NoSpeedRestriction), parseLine("high speed approved", air))
        assertEquals(listOf(Cmd.Deviation(false)), parseLine("deviation not approved", air))

        val sim = sim().apply { pilotCalls = true }
        val p = plane(sim, "THA352", Vec(0.0, -40.0), 9000.0, 360.0)
        // nothing asked: the pilot wants to know what is approved
        assertTrue(sim.apply(p, parseLine("approved", air)!!).first.startsWith("Say again"))
        sim.weather += WeatherCell(Vec(1.0, -25.0), 5.0, List(10) { 1.0 })
        val calls = mutableListOf<String>()
        repeat(5) { sim.tick(1.0).filterIsInstance<Event.PilotCall>().forEach { calls += it.text } }
        assertTrue(calls.any { "request deviation" in it }, calls.toString())
        val reply = sim.apply(p, parseLine("approved", air)!!).first
        assertTrue(reply.startsWith("Deviating"), reply)
        assertEquals(Phase.DEVIATING, p.phase)
    }

    @Test fun expedite() {
        assertEquals(listOf(Cmd.Altitude(3000), Cmd.Expedite()), parseCommands("A30 X"))
        assertEquals(listOf(Cmd.Expedite()), parseCommands("EXD"))
        assertEquals(listOf(Cmd.Altitude(3000), Cmd.Expedite()), parseLine("descend 3000 feet expedite descent", air))
        assertEquals(listOf(Cmd.Expedite(2000)), parseLine("descend at 2000 feet per minute or greater", air)?.filterIsInstance<Cmd.Expedite>())
        val sim = sim()
        val norm = plane(sim, "THA350", Vec(0.0, -40.0), 10000.0, 360.0)
        val fast = plane(sim, "THA351", Vec(10.0, -40.0), 10000.0, 360.0)
        sim.apply(norm, parseCommands("A30")!!)
        val reply = sim.apply(fast, parseCommands("A30 X")!!).first
        assertTrue(reply.contains("expediting descent to tree thousand feet", ignoreCase = true), reply)
        repeat(60) { sim.tick(1.0) }
        assertTrue(norm.alt - fast.alt > 1000, "normal ${norm.alt} expedited ${fast.alt}")
        repeat(300) { sim.tick(1.0) }
        assertEquals(null, fast.expediteFpm)
    }

    @Test fun approachProcedures() {
        assertEquals(listOf(Cmd.Ils("32R", "KARBO")), parseCommands("ILS 32R VIA KARBO"))
        assertEquals(listOf(Cmd.Ils("32R", "KARBO")), parseCommands("ILS32R VIA KARBO"))
        assertEquals(listOf(Cmd.Hold("KARBO")), parseCommands("HOLD KARBO"))
        assertEquals(listOf(Cmd.Ils("32R", "KARBO")), parseLine("cleared ILS approach runway 32R via KARBO", air))
        assertEquals(listOf(Cmd.Hold("KARBO")), parseLine("hold at KARBO as published", air))
        assertEquals(listOf(Cmd.Ils("32R")), parseLine("cleared ILS approach runway 32R", air))

        // via KARBO (the end of the 3J STARs): flies KARBO → MOTKA (IF) → KK957 (FAF) on its own, descending, and lands
        val sim = sim()
        val iaf = air.fix("KARBO")!!
        val p = plane(sim, "THA350", Vec(iaf.pos.x + 8, iaf.pos.y - 6), 9000.0, 300.0, ias = 230.0)
        val reply = sim.apply(p, parseCommands("ILS 32R VIA KARBO")!!).first
        assertTrue(reply.contains("via KARBO"), reply)
        assertEquals(Phase.APPROACH_TRANSITION, p.phase)
        val seen = mutableSetOf<String>()
        var maxAlt = p.alt
        repeat(900) {
            sim.tick(1.0); p.fsm.procFix?.let { seen += it.name }
            if (p.phase == Phase.APPROACH_TRANSITION) { assertTrue(p.alt <= maxAlt + 1, "climbed"); maxAlt = p.alt }
            if (p.phase == Phase.ON_GLIDESLOPE && p.fsm.rwy != null) sim.apply(p, parseCommands("HO")!!)
        }
        assertEquals(setOf("KARBO", "MOTKA", "KK957"), seen)
        assertEquals(Phase.LANDED, p.phase, sim.renderScope(1))

        // published missed approach: climb to 5500, then the hold at EGURI
        val g = Plane("MAS1", "Malaysian", air.types.getValue("A320"), r32r.thr + unit(r32r.course + 180).let { Vec(it.x * 12, it.y * 12) }, 3000.0, r32r.course, 180.0, star)
        sim.planes += g
        sim.apply(g, parseCommands("H${r32r.course.toInt()} ILS 32R")!!)
        repeat(30) { sim.tick(1.0) }
        sim.apply(g, parseCommands("GA")!!)
        assertEquals(Phase.GO_AROUND, g.phase)
        repeat(420) { sim.tick(1.0) }
        assertEquals(Phase.HOLDING, g.phase, sim.renderScope(1))
        assertEquals("EGURI", g.fsm.holdFix?.name)
        repeat(400) { sim.tick(1.0) }
        assertTrue((g.pos - air.fix("EGURI")!!.pos).len() < 8, "stays near the hold fix")

        // ATC hold at the IF
        val h = plane(sim, "THA352", Vec(20.0, -30.0), 6000.0, 300.0)
        sim.apply(h, parseCommands("HOLD KARBO")!!)
        assertEquals(Phase.HOLDING, h.phase)
    }

    @Test fun holdEntrySectors() {
        // right turns, inbound 360: direct 290..110, teardrop 110..180, parallel 180..290
        assertEquals(HoldEntry.DIRECT, holdEntryFor(360.0, 360.0, false))
        assertEquals(HoldEntry.DIRECT, holdEntryFor(100.0, 360.0, false))
        assertEquals(HoldEntry.TEARDROP, holdEntryFor(150.0, 360.0, false))
        assertEquals(HoldEntry.PARALLEL, holdEntryFor(220.0, 360.0, false))
        // left turns mirror it
        assertEquals(HoldEntry.TEARDROP, holdEntryFor(210.0, 360.0, true))
        assertEquals(HoldEntry.PARALLEL, holdEntryFor(140.0, 360.0, true))
        assertEquals(HoldEntry.DIRECT, holdEntryFor(260.0, 360.0, true))
    }

    @Test fun papgoHoldsLeftTurnsOnItsSide() {
        val sim = sim()
        val f = air.fix("PAPGO")!!
        // arriving along the inbound course (091): direct entry
        val p = plane(sim, "L1", unit(91.0).let { Vec(f.pos.x - it.x * 8, f.pos.y - it.y * 8) }, 5000.0, 91.0, ias = 210.0)
        sim.apply(p, parseCommands("HOLD PAPGO")!!)
        assertEquals(Phase.HOLDING, p.phase)
        assertTrue(p.fsm.holdLeft, "PAPGO is published with left turns")
        assertEquals(91.0, p.fsm.holdInbound)
        repeat(150) { sim.tick(1.0) } // to the fix and onto the outbound leg
        var left = 0; var right = 0
        repeat(600) {
            sim.tick(1.0)
            val rel = p.pos - f.pos
            val u = unit(91.0)
            val cross = rel.x * u.y - rel.y * u.x // > 0: right of the inbound course
            if (cross > 0.5) right++ else if (cross < -0.5) left++
        }
        assertEquals(Phase.HOLDING, p.phase)
        assertTrue(left > right * 4, "pattern on the left of the inbound course: left=$left right=$right")
        assertTrue((p.pos - f.pos).len() < 8, "stays near the hold fix")
    }

    @Test fun publishedHoldAtKakak() {
        val sim = sim()
        val f = air.fix("KAKAK")!!
        val p = plane(sim, "K1", Vec(f.pos.x + 10, f.pos.y + 10), 21000.0, 225.0, ias = 250.0)
        sim.apply(p, parseCommands("HOLD KAKAK")!!)
        assertEquals(Phase.HOLDING, p.phase)
        assertEquals(154.0, p.fsm.holdInbound) // ENR 3.6: inbound 154, right turns, 1.5 min
        assertFalse(p.fsm.holdLeft)
        assertEquals(90.0, p.fsm.holdOutboundS)
        repeat(900) { sim.tick(1.0) }
        assertEquals(Phase.HOLDING, p.phase)
        assertTrue((p.pos - f.pos).len() < 10, "stays near the hold fix")
    }

    @Test fun orbits() {
        assertEquals(listOf(Cmd.Orbit('L', 1)), parseCommands("ORB L"))
        assertEquals(listOf(Cmd.Orbit('R', 2)), parseCommands("ORB R2"))
        assertEquals(listOf(Cmd.Orbit('L', null)), parseCommands("ORB L*"))
        assertEquals(listOf(Cmd.Orbit('L', 1)), parseLine("make one orbit left", air))
        assertEquals(listOf(Cmd.Orbit('R', 2)), parseLine("make two orbits right for spacing", air))
        assertEquals(listOf(Cmd.Orbit('L', null)), parseLine("orbit left until advised", air))

        val sim = sim().apply { pilotCalls = true }
        val p = plane(sim, "THA350", Vec(0.0, -40.0), 8000.0, 360.0)
        assertTrue(sim.apply(p, parseCommands("ORB L")!!).first.startsWith("Orbit left"))
        assertEquals(Phase.ORBITING, p.phase)
        val calls = mutableListOf<String>()
        repeat(140) { sim.tick(1.0).filterIsInstance<Event.PilotCall>().forEach { calls += it.text } }
        // one standard-rate 360 (~2 min), back on its heading and vectors, same altitude
        assertEquals(Phase.VECTORED, p.phase)
        assertTrue(calls.any { "orbit complete" in it }, calls.toString())
        repeat(20) { sim.tick(1.0) }
        assertTrue(abs(angleDiff(p.hdg, 360.0)) < 5, "hdg ${p.hdg}")
        assertEquals(8000.0, p.alt, 1.0)

        // until advised: still orbiting after 6 minutes, a heading ends it
        sim.apply(p, parseCommands("ORB R*")!!)
        repeat(360) { sim.tick(1.0) }
        assertEquals(Phase.ORBITING, p.phase)
        sim.apply(p, parseCommands("H090")!!)
        assertEquals(Phase.VECTORED, p.phase)
    }

    // ---- end of the STAR: approach clearances and the clearance limit, on every real STAR ----

    @Test fun stoppedDeparturesWaitForTheRelease() {
        val sim = sim().apply { towerCoordination = true }
        sim.setDeparturesStopped(true)
        val dep = (1..20).firstNotNullOf { sim.spawnDeparture(fromStand = true)?.takeIf { it.taxiOut != null } }
        var t = 0
        while (dep.release != ReleaseState.REQUESTED && t < 3000) { sim.tick(1.0); t++ }
        assertEquals(TaxiOutStage.HOLDING, dep.taxiOut?.stage)
        assertTrue(sim.towerNotes.any { "request release ${dep.callsign}" in it.second }, sim.towerNotes.toString())
        // unanswered: it waits, and after two minutes costs a point, once
        repeat(200) { sim.tick(1.0) }
        assertEquals(TaxiOutStage.HOLDING, dep.taxiOut?.stage)
        assertEquals(1, sim.scoreEvents.count { it.reason == "unanswered" && dep.callsign in it.cs })
        // "hold": still waiting; released: off it goes
        sim.answerRelease(dep, false); repeat(30) { sim.tick(1.0) }
        assertEquals(TaxiOutStage.HOLDING, dep.taxiOut?.stage)
        sim.answerRelease(dep, true)
        t = 0
        while (dep.taxiOut != null && t < 600) { sim.tick(1.0); t++ }
        assertNull(dep.taxiOut, "airborne after the release")
        // resumed: the next one goes without asking
        sim.setDeparturesStopped(false)
        val next = (1..20).firstNotNullOf { sim.spawnDeparture(rwyId = dep.taxiOut?.rwy?.id ?: "", fromStand = true)?.takeIf { it.taxiOut != null && !sim.sidCrossesArrivals(it, it.taxiOut!!.rwy) } }
        t = 0
        while (next.taxiOut != null && t < 3000) { sim.tick(1.0); t++ }
        assertEquals(ReleaseState.NONE, next.release)
    }

    @Test fun towerAsksForAGapAndScoresIt() {
        val sim = sim().apply { towerCoordination = true }
        val mixed = air.runways.first { r -> r.active && r.departures && air.stars.any { it.runway == r.id } }
        val dep = (1..20).firstNotNullOf { sim.spawnDeparture(rwyId = mixed.id, fromStand = true)?.takeIf { it.taxiOut != null } }
        var t = 0
        while (dep.taxiOut?.stage != TaxiOutStage.HOLDING && t < 3000) { sim.tick(1.0); t++ }
        // a stream at 3 NM: no room for the departure
        val lead = onFinalTo(sim, mixed, "MAS71", 3.0)
        val follow = onFinalTo(sim, mixed, "MAS72", 6.0)
        sim.tick(1.0)
        val g = sim.gapRequests.single()
        assertEquals(lead.callsign, g.after); assertEquals(dep.callsign, g.dep)
        assertTrue(g.nm in 4..9, "asked ${g.nm} NM")
        assertTrue(sim.towerNotes.any { "request ${g.nm} miles behind ${lead.callsign}" in it.second }, sim.towerNotes.toString())
        // the follower stays 3 NM behind: the gap is not given
        t = 0
        while (lead.phase != Phase.LANDED && t < 600) { sim.tick(1.0); t++ }
        assertEquals(-1, sim.scoreEvents.single { it.reason == "gap" }.delta, sim.scoreEvents.toString())
        assertTrue(follow.phase.onLocaliser || follow.phase == Phase.LANDED)
    }

    @Test fun aReleaseNeverSendsAnArrivalAround() {
        // a departure holding short of the arrival runway, for each arrival distance: tower's release must never cause
        // a "runway occupied" go-around, and must not wait for an arrival that is far enough out
        val mixed = air.runways.first { it.active && it.departures }
        var released = 0; var held = 0
        for (nm in listOf(2.0, 3.0, 4.0, 5.0, 6.0, 8.0, 12.0)) {
            val sim = sim()
            val dep = (1..20).firstNotNullOf { sim.spawnDeparture(rwyId = mixed.id, fromStand = true)?.takeIf { it.taxiOut != null } }
            var t = 0
            while (dep.taxiOut?.stage.let { it != null && it != TaxiOutStage.HOLDING } && t < 3000) { sim.tick(1.0); t++ }
            val fresh = onFinalTo(sim, mixed, "MAS${10 + nm.toInt()}", nm)
            val clear = sim.takeoffClear(dep, mixed)
            if (clear) released++ else held++
            t = 0
            while (!fresh.phase.terminal && fresh.phase != Phase.GO_AROUND && t < 900) { sim.tick(1.0); t++ }
            if (clear) assertEquals(Phase.LANDED, fresh.phase, "released with an arrival at $nm NM: ${fresh.fsm.goAroundReason}")
        }
        assertTrue(released > 0 && held > 0, "released $released, held $held")
    }

    private fun onFinalTo(sim: Sim, r: Runway, cs: String, nm: Double): Plane {
        val pos = r.thr + unit(r.course + 180).let { Vec(it.x * nm, it.y * nm) }
        val p = Plane(cs, "x", air.types.getValue("A320"), pos, r.elevationFt + nm * GS_FT_PER_NM, r.course, 150.0, star)
        p.vel = unit(r.course).let { Vec(it.x * 150 / 3600, it.y * 150 / 3600) }
        sim.planes += p
        sim.apply(p, parseCommands("H${r.course.toInt()} ILS ${r.id}")!!)
        p.fsm.process(Sensed(Facts(locCapture = true)))
        p.fsm.process(Sensed(Facts(gsCapture = true)))
        return p
    }

    @Test fun departuresSplitByRunwayShareAndFlyThatRunwaysSid() {
        val sim = sim()
        val off = (1..400).mapNotNull { sim.spawnDeparture() }.groupingBy { it.sid?.runway ?: "none" }.eachCount()
        val share = air.runways.filter { it.departures }.associate { it.id to it.departureShare }
        assertEquals(share.keys, off.keys, "every departure runway used, every departure on a SID: $off")
        // the biggest share takes the most departures
        assertEquals(share.maxBy { it.value }.key, off.maxBy { it.value }.key, off.toString())
        // a departures-only runway takes no arrivals: no STAR leads to it, ILS refused
        for (r in air.runways.filter { it.departures && !it.active }) {
            assertTrue(air.stars.none { it.runway == r.id }, r.id)
            assertNull(air.runway(r.id))
        }
    }

    @Test fun aStarCanBeReassigned() {
        val from = air.stars.first(); val to = air.stars.first { it.entry !== from.entry && it.legs.size >= 3 }
        val spoken = "${to.name.substringBefore(' ')} ${Phrase.digits(to.name.substringAfter(' ').dropLast(1))} ${phonetic(to.name.last())} arrival"
        assertEquals(listOf(Cmd.Star(to.name)), parseLine("cleared $spoken", air))
        assertEquals(listOf(Cmd.Star(to.name)), parseLine("cleared ${to.name.lowercase()} arrival", air))
        val sim = sim()
        // on its own STAR: re-assigned, it joins the new one at the fix nearest to it
        val p = arrival(sim, from)
        val reply = sim.apply(p, parseLine("cleared ${to.name} arrival", air)!!).first
        assertSame(to, p.fsm.star, reply)
        assertEquals(Phase.ON_STAR, p.phase)
        assertTrue(reply.contains("arrival, next"), reply)
        assertEquals(to.legs.indices.minBy { (to.legs[it].fix.pos - p.pos).len() }, p.fsm.leg)
        // vectored, then "direct <entry>, <STAR>": back on a STAR from that fix
        val q = arrival(sim, from, "MAS2")
        sim.apply(q, parseCommands("H090")!!)
        sim.apply(q, parseLine("proceed direct ${to.entry.name} then ${to.name} arrival", air)!!)
        assertSame(to, q.fsm.star); assertEquals(0, q.fsm.leg); assertEquals(Phase.ON_STAR, q.phase)
        // a name that is no STAR is refused, and nothing changes
        val r = arrival(sim, from, "MAS3")
        assertTrue(sim.apply(r, parseLine("cleared ABCDE 9Z arrival", air)!!).first.contains("unable unknown arrival", ignoreCase = true))
        assertSame(from, r.fsm.star)
        // by its fix alone, typo and all; the STAR it is already on is read back, not refused
        val fixOnly = from.name.substringBefore(' ')
        assertEquals(listOf(Cmd.Star(fixOnly)), parseLine("cleared ${fixOnly.lowercase()} arival", air))
        // a grammar word one edit from another is not "corrected" into it
        assertEquals(listOf(Cmd.Refuse(inNm = 10)), parseLine("expect lower in 10 miles", air))
        val legBefore = r.fsm.leg
        val again = sim.apply(r, parseLine("cleared ${fixOnly.lowercase()} arival", air)!!).first
        assertFalse(again.contains("unable", ignoreCase = true), again)
        assertTrue(again.contains("arrival, next"), again)
        assertSame(from, r.fsm.star); assertEquals(legBefore, r.fsm.leg)
    }

    @Test fun aShortcutIsAskedOnlyWhenItPaysAndJumpsNobody() {
        fun along(st: Star) = st.legs.zipWithNext { a, b -> (b.fix.pos - a.fix.pos).len() }.sum()
        val st = air.stars.first { along(it) - (it.legs.last().fix.pos - it.entry.pos).len() > 5 }
        val last = st.legs.last()
        val direct = (last.fix.pos - st.entry.pos).len()
        val profileAlt = (last.altFt ?: MISSED_APPROACH_ALT.toInt()) + direct / 1.2 * GS_FT_PER_NM
        val sim = sim()
        val p = arrival(sim, st).apply { alt = profileAlt }
        assertTrue(sim.directWorthAsking(p), "alone, on profile, saving track miles")
        // too high for the shortcut: it couldn't get down in time
        p.alt = (last.altFt ?: MISSED_APPROACH_ALT.toInt()) + direct * 1.5 * GS_FT_PER_NM
        assertFalse(sim.directWorthAsking(p), "too high")
        p.alt = profileAlt
        // an arrival 3 NM ahead on the direct line, on the last leg of the same STAR: the shortcut would close on it
        val u = (last.fix.pos - st.entry.pos).let { Vec(it.x / it.len(), it.y / it.len()) }
        arrival(sim, st, "MAS2").apply {
            pos = st.entry.pos + Vec(u.x * 3, u.y * 3); alt = profileAlt - 1000
            fsm.process(DirectEvent(last.fix, st.legs.lastIndex))
        }
        assertFalse(sim.directWorthAsking(p), "traffic ahead")
    }

    private fun arrival(sim: Sim, st: Star, cs: String = "MAS1") =
        Plane(cs, "Malaysian", air.types.getValue("A320"), st.entry.pos, 10000.0, (st.legs[1].fix.pos - st.entry.pos).bearing(), 250.0, st)
            .also { it.viaStarInit = true; sim.planes += it }

    /** Flies [p] to the end; returns the closest it came to each fix. */
    private val trace = mutableListOf<String>()
    private fun flyOut(sim: Sim, p: Plane, fixes: List<Fix>): Map<String, Double> {
        val closest = fixes.associate { it.name to Double.MAX_VALUE }.toMutableMap()
        trace.clear(); var last: Phase? = null
        repeat(4000) {
            if (!p.phase.terminal && p.ground == null) {
                sim.tick(1.0); for (f in fixes) closest[f.name] = minOf(closest[f.name]!!, (f.pos - p.pos).len())
                if (p.phase != last) { last = p.phase; trace += "t$it ${p.phase} hdg${p.hdg.toInt()} alt${p.alt.toInt()} fix${p.fsm.procFix?.name ?: p.fsm.fix?.name}" }
            }
        }
        return closest
    }

    @Test fun clearedOnTheStarLandsOnEveryRunway() {
        for (st in air.stars) {
            val sim = sim()
            val p = arrival(sim, st)
            val reply = sim.apply(p, parseCommands("ILS ${st.runway}")!!).first
            assertTrue(reply.contains("cleared ILS", ignoreCase = true), "${st.name}: $reply")
            val app = air.approach(st.runway)!!
            val ifixes = app.legsVia(st.legs.last().fix.name)!!.map { it.fix }
            val seen = flyOut(sim, p, ifixes)
            assertEquals(Phase.LANDED, p.phase, "${st.name}: $trace")
            assertEquals(st.runway, p.fsm.rwy?.id)
            // flew the published transition from the STAR's end: every fix of it, the IF included
            for ((n, d) in seen) assertTrue(d < 2.0, "${st.name}: passed $n at $d NM")
        }
    }

    @Test fun clearedViaAnotherTransitionGoesThere() {
        for (st in air.stars) {
            val app = air.approach(st.runway)!!
            val via = app.transitions.keys.firstOrNull { it != st.legs.last().fix.name } ?: continue
            val sim = sim()
            val p = arrival(sim, st)
            sim.apply(p, parseCommands("ILS ${st.runway} VIA $via")!!)
            val seen = flyOut(sim, p, listOf(air.fix(via)!!))
            assertEquals(Phase.LANDED, p.phase, "${st.name} via $via: ${p.phase}")
            assertTrue(seen[via]!! < 2.0, "${st.name}: passed $via at ${seen[via]}")
        }
    }

    @Test fun clearedAfterDescendVia() {
        for (st in air.stars) {
            val sim = sim()
            val p = arrival(sim, st)
            sim.apply(p, parseCommands("DVS")!!)
            repeat(60) { sim.tick(1.0) }
            sim.apply(p, parseCommands("ILS ${st.runway}")!!)
            flyOut(sim, p, emptyList())
            assertEquals(Phase.LANDED, p.phase, "${st.name}: ${p.phase}")
        }
    }

    @Test fun clearedAfterDirectToTheStarEnd() {
        for (st in air.stars) {
            val sim = sim()
            val p = arrival(sim, st)
            val end = st.legs.last().fix
            // off the STAR on a vector, then direct to its end, then cleared
            sim.apply(p, parseCommands("H${p.hdg.roundToIntHdg()} A60")!!)
            sim.apply(p, parseCommands("DCT ${end.name}")!!)
            assertEquals(Phase.DIRECT, p.phase)
            val reply = sim.apply(p, parseCommands("ILS ${st.runway}")!!).first
            val seen = flyOut(sim, p, listOf(end))
            assertEquals(Phase.LANDED, p.phase, "${st.name}: $reply $trace")
            assertTrue(seen[end.name]!! < 2.0, "${st.name}: passed ${end.name} at ${seen[end.name]}")
            // and on the STAR: direct to its end keeps the STAR, then cleared
            val sim2 = sim()
            val q = arrival(sim2, st, "MAS2")
            sim2.apply(q, parseCommands("DCT ${end.name}")!!)
            assertEquals(Phase.ON_STAR, q.phase)
            sim2.apply(q, parseCommands("ILS ${st.runway}")!!)
            flyOut(sim2, q, emptyList())
            assertEquals(Phase.LANDED, q.phase, "${st.name} on STAR: ${q.phase}")
        }
    }

    @Test fun holdsAtTheClearanceLimit() {
        val st = air.stars.first()
        val sim = sim().apply { pilotCalls = true }
        val p = arrival(sim, st)
        val end = st.legs.last().fix
        val calls = mutableListOf<String>()
        repeat(1500) { sim.tick(1.0).filterIsInstance<Event.PilotCall>().filter { it.plane === p }.forEach { calls += it.text } }
        assertEquals(Phase.HOLDING, p.phase)
        assertSame(end, p.fsm.holdFix)
        assertTrue(calls.any { "holding at ${end.name}" in it }, calls.toString())
        // stays near the fix, then an approach clearance from the hold still lands
        assertTrue((end.pos - p.pos).len() < 8, "${(end.pos - p.pos).len()} NM from ${end.name}")
        sim.apply(p, parseCommands("ILS ${st.runway}")!!)
        flyOut(sim, p, emptyList())
        assertEquals(Phase.LANDED, p.phase, "${p.phase}")
    }

    // ---- SIDs ----

    @Test fun sidsAreRealAndReachable() {
        assertTrue(air.sids.isNotEmpty())
        for (s in air.sids) {
            val r = air.runway(s.runway); assertNotNull(r, s.name)
            assertTrue((s.legs.first().fix.pos - r.thr).len() < 10, "${s.name} starts near the runway")
            assertTrue(s.legs.last().fix.pos.len() > 30, "${s.name} ends out in the TMA")
        }
        assertEquals(listOf(Cmd.ClimbVia(24000)), parseCommands("CVS FL240"))
        assertEquals(listOf(Cmd.ClimbVia(null)), parseCommands("CVS"))
        assertEquals(listOf(Cmd.ClimbVia(24000)), parseLine("climb via SID to flight level 240", air))
    }

    @Test fun departuresFlyTheirSidAndLeaveAtItsEnd() {
        for (s in air.sids) {
            val sim = sim().apply { pilotCalls = true }
            val p = sim.spawnDeparture("MAS77", "A320", s.runway, s.legs.last().fix.pos.bearing())!!
            assertSame(s, p.sid, "picked by the exit bearing")
            assertTrue(sim.initialCall(p, "A").endsWith("${Phrase.procedure(s.name)} departure"), sim.initialCall(p, "A"))
            val reply = sim.apply(p, parseCommands("CVS FL240")!!).first
            assertTrue(reply.startsWith("Climbing via ${Phrase.procedure(s.name)} departure"), reply)
            val closest = s.legs.drop(p.sidLeg).associate { it.fix.name to Double.MAX_VALUE }.toMutableMap()
            repeat(2000) {
                if (!p.phase.terminal) { sim.tick(1.0); for (l in s.legs) closest.computeIfPresent(l.fix.name) { _, d -> minOf(d, (l.fix.pos - p.pos).len()) } }
            }
            assertEquals(Phase.LEFT_SECTOR, p.phase, s.name)
            assertTrue(p.alt >= 10000, "${s.name}: left at ${p.alt}")
            for ((n, d) in closest) assertTrue(d < 2.0, "${s.name}: passed $n at $d NM")
            assertEquals(1, sim.departed)
        }
    }

    @Test fun aDepartureTaxisOutAndWaitsForTheArrivalBeforeTakingOff() {
        val s = air.sids.first { it.runway == "32R" }
        val sim = sim()
        val d = sim.spawnDeparture("MAS79", "A320", "32R", s.legs.last().fix.pos.bearing(), fromStand = true)!!
        val m = assertNotNull(d.taxiOut, "starts at a stand")
        assertTrue(d !in sim.active(), "not on the scope before take-off")
        var t = 0
        while (m.stage != TaxiOutStage.HOLDING && t < 1800) { sim.tick(1.0); t++ }
        assertEquals(TaxiOutStage.HOLDING, m.stage, "reached the holding point in $t s")
        // an arrival on a 3 NM final: the tower holds the departure until it has landed and vacated
        val arr = onFinal(sim, "MAS80", 3.0, "A320")
        var heldWhileClose = true
        t = 0
        while (d.taxiOut != null && t < 900) {
            sim.tick(1.0); t++
            if (m.stage != TaxiOutStage.HOLDING && arr.ground?.stage.let { it == null || it == GroundStage.ROLLOUT }) heldWhileClose = false
        }
        assertTrue(heldWhileClose, "lined up only after the arrival was off the runway")
        assertNull(d.taxiOut, "took off")
        assertEquals("", arr.fsm.goAroundReason, "the arrival did not go around")
        assertTrue(d in sim.active() && d.phase == Phase.DEPARTING, "airborne on its SID: ${d.phase}")
        repeat(60) { sim.tick(1.0) }
        assertTrue(d.alt > 1000, "climbing: ${d.alt}")
    }

    @Test fun vectorTakesADepartureOffItsSid() {
        val s = air.sids.first()
        val sim = sim()
        val p = sim.spawnDeparture("MAS78", "A320", s.runway, s.legs.last().fix.pos.bearing())!!
        sim.apply(p, parseCommands("H090 FL150")!!)
        assertNull(p.sid)
        repeat(120) { sim.tick(1.0) }
        assertTrue(abs(angleDiff(p.hdg, 90.0)) < 5, "hdg ${p.hdg}")
        assertTrue(sim.apply(p, parseCommands("CVS")!!).first.contains("unable", ignoreCase = true))
    }

    // ---- controller positions: the other side is flown by the AI controller ----

    private fun posSim(pos: Position) = Sim(air, Random(5), position = pos, aiOthers = true)
        .apply { nextSpawn = 1e9; windKt = 0.0; windDrifts = false; weatherEnabled = false; readbackErrorRate = 0.0; pilotCalls = true }

    @Test fun approachPositionLeavesDeparturesToTheAi() {
        val sim = posSim(Position.APPROACH)
        val s = air.sids.first()
        val d = sim.spawnDeparture("AXM1", "A320", s.runway, s.legs.last().fix.pos.bearing())!!
        assertTrue(d.ai)
        val calls = mutableListOf<Event>()
        repeat(2000) { if (!d.phase.terminal) calls += sim.tick(1.0).filter { it.plane === d && it !is Event.Changed } }
        assertEquals(Phase.LEFT_SECTOR, d.phase, "AI climbs it via the SID and hands it off")
        assertTrue(d.alt >= 10000)
        assertEquals(0, sim.score, "the other position's traffic is never scored")
        assertTrue(calls.none { it is Event.PilotCall }, calls.toString())
    }

    @Test fun departurePositionLeavesArrivalsToTheAi() {
        val sim = posSim(Position.DEPARTURE)
        val landed = air.stars.map { st ->
            Plane("AI" + st.name.take(3), "Malaysian", air.types.getValue("A320"), st.entry.pos, 12000.0,
                (st.legs[1].fix.pos - st.entry.pos).bearing(), 250.0, st)
        }
        val dep = sim.spawnDeparture("AXM2", "A320", air.sids.first().runway, 0.0)!!
        assertFalse(dep.ai)
        // one arrival every three minutes, as a real flow
        var t = 0
        while (t < 7000 && sim.gameOver == null && (t < landed.size * 180 || landed.any { !it.phase.terminal && it.ground == null })) {
            if (t % 180 == 0 && t / 180 < landed.size) landed[t / 180].let { sim.planes += it; sim.markAi(it); assertTrue(it.ai) }
            sim.tick(1.0); t++
        }
        assertNull(sim.gameOver)
        // every arrival sequenced and landed by the AI, none lost
        for (p in landed) assertEquals(Phase.LANDED, p.phase,
            "${p.callsign} ${p.fsm.star.name} hold ${p.fsm.holdFix?.name} rwy ${p.fsm.rwy?.id}; " + landed.joinToString { "${it.callsign}:${it.phase}" })
        assertEquals(0, sim.landed, "AI landings are not the player's")
    }

    // ---- pilot radio: realistic, varied, rate-limited ----

    @Test fun departureAsksForHigherOncePerLevelAfterSittingLevel() {
        val sim = sim().apply { pilotCalls = true }
        val p = sim.spawnDeparture("AXM3", "A320", air.sids.first().runway, 0.0)!!
        sim.apply(p, parseCommands("A60")!!)
        val calls = mutableListOf<Pair<Double, String>>()
        repeat(900) { sim.tick(1.0).filterIsInstance<Event.PilotCall>().filter { it.plane === p }.forEach { calls += sim.simTime to it.text } }
        val asks = calls.filter { "request" in it.second && ("higher" in it.second || "climb" in it.second) }
        assertEquals(1, asks.size, calls.toString())
        // only after it had been level for a while
        val levelAt = calls.first { "maintaining" in it.second }.first
        assertTrue(asks[0].first - levelAt >= LEVEL_BEFORE_REQUEST_S, calls.toString())
    }

    @Test fun speedBelowMinimumIsRefusedWithTheMinimum() {
        val sim = sim()
        val p = plane(sim, "MAS5", Vec(0.0, -30.0), 9000.0, 360.0)
        val reply = sim.apply(p, parseCommands("S100")!!).first
        assertTrue(reply.contains("unable speed one hundred", ignoreCase = true) || reply.contains("unable speed one zero zero", ignoreCase = true), reply)
        assertTrue("minimum speed" in reply, reply)
    }

    @Test fun optionalCallsAreRateLimited() {
        val sim = sim().apply { pilotCalls = true }
        // ten idle departures sitting level: at most one optional request every OPTIONAL_GAP_S
        // one departure a minute, each on its own heading and level so they never meet
        val ps = mutableListOf<Plane>()
        val asks = mutableListOf<Double>()
        repeat(1500) { t ->
            if (t % 60 == 0 && ps.size < 10) { val i = ps.size + 1
                ps += sim.spawnDeparture("AXM1$i", "A320", air.sids.first().runway, i * 36.0)!!
                    .also { sim.apply(it, parseCommands("H${(i * 36).toString().padStart(3, '0')} A${40 + i * 10}")!!) } }
            sim.tick(1.0).filterIsInstance<Event.PilotCall>().filter { "request" in it.text }.forEach { _ -> asks += sim.simTime }
        }
        assertNull(sim.gameOver)
        assertTrue(asks.size >= 2, asks.toString())
        assertTrue(asks.zipWithNext().all { (a, b) -> b - a >= OPTIONAL_GAP_S }, asks.toString())
        assertTrue(ps.isNotEmpty())
    }

    @Test fun publishedApproachFixesLieOnTheLocaliser() {
        for (a in air.approaches) {
            val r = air.runway(a.runway) ?: continue
            // the IF (last fix of each transition) and the final fixes
            val fixes = (a.transitions.values.map { it.last().fix } + a.final.map { it.fix }).toSet()
            for (f in fixes) {
                val u = unit(r.course); val d = f.pos - r.thr
                val xt = d.x * u.y - d.y * u.x
                assertTrue(abs(xt) < 0.1, "${a.name}: ${f.name} is ${"%.2f".format(xt)} NM off the localiser")
            }
        }
    }

    @Test fun refusingARequest() {
        assertEquals(listOf(Cmd.Refuse()), parseLine("unable", air))
        assertEquals(listOf(Cmd.Refuse()), parseLine("unable, due traffic", air))
        assertEquals(listOf(Cmd.Refuse()), parseLine("unable higher due traffic", air))
        assertEquals(listOf(Cmd.Ack(AckKind.NEGATIVE), Cmd.Refuse(inNm = 10)), parseLine("negative, expect direct in 10 miles", air))
        assertEquals(listOf(Cmd.Refuse(), Cmd.Refuse(inMin = 5)), parseLine("unable, expect higher in 5 minutes", air))
        assertEquals(listOf(Cmd.Refuse()), parseCommands("UNABLE"))
        assertEquals(listOf(Cmd.Deviation(false)), parseLine("unable deviation", air))

        val sim = sim().apply { pilotCalls = true }
        val p = sim.spawnDeparture("AXM9", "A320", air.sids.first().runway, 0.0)!!
        sim.apply(p, parseCommands("H360 A60")!!)
        fun asks(n: Int) = (1..n).flatMap { sim.tick(1.0).filterIsInstance<Event.PilotCall>().filter { it.plane === p && "request" in it.text } }
        assertEquals(1, asks(400).size)
        assertNotNull(p.pendingRequest)
        // plain negative: brief roger, and no repeat for a few minutes
        assertEquals("Roger, ${Phrase.callsign(p)}", sim.apply(p, listOf(Cmd.Ack(AckKind.NEGATIVE))).first)
        assertNull(p.pendingRequest)
        sim.apply(p, parseCommands("A70")!!)
        assertEquals(0, asks((REFUSED_REQUEST_S - 10).toInt()).size, "refused: quiet for a while")
        // "expect higher in 3 minutes": asks again, but only after that
        val q = sim.spawnDeparture("AXM8", "A320", air.sids.first().runway, 90.0)!!
        sim.apply(q, parseCommands("H090 A50")!!)
        var t0 = 0.0
        repeat(400) { if (sim.tick(1.0).any { it is Event.PilotCall && it.plane === q && "request" in it.text }) t0 = sim.simTime }
        assertTrue(t0 > 0)
        val refusedAt = sim.simTime
        sim.apply(q, parseLine("unable, expect higher in 3 minutes", air)!!)
        var again = 0.0
        repeat(400) { if (again == 0.0 && sim.tick(1.0).any { it is Event.PilotCall && it.plane === q && "request" in it.text }) again = sim.simTime }
        assertTrue(again >= refusedAt + 180, "re-asked at $again, refused at $refusedAt")
        // on the STAR: "roger, continuing on the STAR"
        val a = Plane("MAS3", "Malaysian", air.types.getValue("A320"), star.entry.pos, 15000.0, 180.0, 280.0, star).also { sim.planes += it }
        assertTrue(sim.apply(a, parseLine("unable", air)!!).first.startsWith("Roger, continuing on the STAR"))
    }

    // ---- parallel regions of the plane machine ----

    @Test fun groundRegionIsIndependentAndOrdered() {
        val f = fsm()
        assertEquals(GroundStage.AIRBORNE, f.ground)
        // no touchdown while flying; ground events never touch the flight phase
        assertEquals(ProcessingResult.IGNORED, f.process(TouchdownEvent))
        assertEquals(ProcessingResult.IGNORED, f.process(AtStandEvent))
        assertEquals(Phase.ON_STAR, f.phase)
        f.drive(HeadingEvent, IlsEvent(r32l), Sensed(established), Sensed(Facts(gsCapture = true)), Sensed(Facts(atThreshold = true)))
        assertEquals(Phase.LANDED, f.phase)
        // out of order is rejected
        assertEquals(ProcessingResult.IGNORED, f.process(AtStandEvent))
        f.drive(TouchdownEvent); assertEquals(GroundStage.ROLLOUT, f.ground)
        f.drive(ExitReachedEvent); assertEquals(GroundStage.TAXI_IN, f.ground)
        f.drive(AtStandEvent); assertEquals(GroundStage.PARKED, f.ground)
        f.drive(ShutdownEvent); assertEquals(GroundStage.GONE, f.ground)
        // flight events after landing are ignored, the ground stage stays
        assertEquals(ProcessingResult.IGNORED, f.process(HeadingEvent))
        assertEquals(Phase.LANDED, f.phase); assertEquals(GroundStage.GONE, f.ground)
    }

    @Test fun ownershipRegionAssignsOnceAndTransfersOnce() {
        val f = fsm()
        assertEquals(Owner.UNASSIGNED, f.owner)
        assertEquals(ProcessingResult.IGNORED, f.process(TransferEvent), "nothing to transfer before assignment")
        assertEquals(ProcessingResult.IGNORED, f.process(AssignEvent(Owner.TRANSFERRED)))
        f.drive(AssignEvent(Owner.AI_APPROACH))
        assertEquals(Owner.AI_APPROACH, f.owner); assertTrue(f.ai)
        assertEquals(ProcessingResult.IGNORED, f.process(AssignEvent(Owner.OURS)), "assigned once")
        // ownership events leave the flight phase alone, flight events leave ownership alone
        f.drive(HeadingEvent)
        assertEquals(Phase.VECTORED, f.phase); assertEquals(Owner.AI_APPROACH, f.owner)
        f.drive(TransferEvent)
        assertEquals(Owner.TRANSFERRED, f.owner); assertTrue(f.ai, "still the AI's traffic for scoring")
        assertEquals(Phase.VECTORED, f.phase)
        assertEquals(ProcessingResult.IGNORED, f.process(TransferEvent))
    }

    @Test fun radioRegionTracksRequestsReportsAndReadbacks() {
        val f = fsm()
        // request: refused → cooldown until the clock passes it; granted → idle
        assertEquals(ProcessingResult.IGNORED, f.process(RequestGrantedEvent), "nothing to grant")
        f.drive(RequestMadeEvent("request direct KARBO"))
        assertEquals("REQ_REQUESTED", f.requestState); assertEquals("request direct KARBO", f.requestText)
        f.drive(RequestRefusedEvent(100.0, later = false))
        assertEquals("REQ_COOLDOWN", f.requestState); assertNull(f.requestText); assertEquals(100.0, f.requestBlockedUntil)
        assertEquals(ProcessingResult.IGNORED, f.process(RequestClockEvent(50.0)))
        f.drive(RequestClockEvent(100.0)); assertEquals("REQ_IDLE", f.requestState); assertEquals(0.0, f.requestBlockedUntil)
        // expect-later re-arms the refused call
        f.drive(CallMadeEvent(RadioCall.DIRECT), RequestMadeEvent("request direct KARBO"), RequestRefusedEvent(300.0, later = true))
        assertEquals("REQ_EXPECT_LATER", f.requestState); assertFalse(f.made(RadioCall.DIRECT))
        f.drive(RequestMadeEvent("x"), RequestClockEvent(300.0)); assertEquals("REQ_IDLE", f.requestState)
        f.drive(RequestMadeEvent("request higher"), RequestGrantedEvent); assertEquals("REQ_IDLE", f.requestState)
        // report and readback sub-regions, independent of each other and of the flight phase
        f.drive(ReportSentEvent(5.0), MisheardEvent(Cmd.Heading(270, null)))
        assertEquals(5.0, f.reportSentAt); assertEquals(Cmd.Heading(270, null), f.misheard)
        f.drive(ReportAckEvent); assertNull(f.reportSentAt); assertNotNull(f.misheard)
        f.drive(ReadbackCorrectEvent); assertNull(f.misheard)
        assertEquals(ProcessingResult.IGNORED, f.process(ReportLapsedEvent))
        // due calls queue and clear one by one
        f.drive(CallDueEvent(DueCall.ORBIT_COMPLETE), CallDueEvent(DueCall.FURTHER_ROUTING))
        assertTrue(f.due(DueCall.ORBIT_COMPLETE) && f.due(DueCall.FURTHER_ROUTING))
        f.drive(DueCallMadeEvent(DueCall.ORBIT_COMPLETE)); assertFalse(f.due(DueCall.ORBIT_COMPLETE)); assertTrue(f.due(DueCall.FURTHER_ROUTING))
        assertEquals(ProcessingResult.IGNORED, f.process(DueCallMadeEvent(DueCall.ORBIT_COMPLETE)))
        assertFalse(f.contacted); f.drive(InitialCallEvent); assertTrue(f.contacted)
        assertEquals(ProcessingResult.IGNORED, f.process(InitialCallEvent))
        assertEquals(Phase.ON_STAR, f.phase)
    }

    @Test fun verticalAndSpeedModesAreExclusiveStates() {
        val f = fsm()
        assertEquals(VerticalMode.INIT, f.vertical)
        assertEquals(ProcessingResult.IGNORED, f.process(ReleaseViaEvent), "nothing to release yet")
        f.drive(VerticalInitEvent(viaStar = true)); assertEquals(VerticalMode.VIA_STAR, f.vertical)
        assertEquals(ProcessingResult.IGNORED, f.process(VerticalInitEvent(false)), "initialised once")
        // a level cancels the via; releasing it leaves the plane on its own level, never back on the via
        f.drive(AssignAltEvent); assertEquals(VerticalMode.ASSIGNED, f.vertical)
        assertEquals(ProcessingResult.IGNORED, f.process(ReleaseViaEvent))
        f.drive(ReleaseAltEvent); assertEquals(VerticalMode.OWN, f.vertical)
        f.drive(ViaStarEvent, ViaStarEvent); assertEquals(VerticalMode.VIA_STAR, f.vertical)
        // speed is its own region
        assertFalse(f.speedAssigned); f.drive(AssignSpeedEvent); assertTrue(f.speedAssigned)
        assertEquals(VerticalMode.VIA_STAR, f.vertical); assertEquals(Phase.ON_STAR, f.phase)
        f.drive(ReleaseSpeedEvent); assertFalse(f.speedAssigned)
    }

    @Test fun orbitResumesTheInterruptedModeThroughHistory() {
        for (start in listOf(Phase.ON_STAR, Phase.DIRECT, Phase.HOLDING)) {
            val f = fsm()
            when (start) {
                Phase.DIRECT -> f.drive(DirectEvent(vkl))
                Phase.HOLDING -> f.drive(HoldEvent(vkl, 90.0))
                else -> {}
            }
            assertEquals(start, f.phase)
            f.drive(OrbitEvent); assertEquals(Phase.ORBITING, f.phase)
            f.drive(Sensed(Facts(orbitDone = false))); assertEquals(Phase.ORBITING, f.phase)
            f.drive(Sensed(Facts(orbitDone = true))); assertEquals(start, f.phase, "back to $start")
        }
        // illegal: no orbit on the localiser, no hold-leg events outside a hold
        val g = fsm().apply { drive(HeadingEvent, IlsEvent(r32l), Sensed(established)) }
        assertEquals(ProcessingResult.IGNORED, g.process(OrbitEvent))
    }

    @Test fun holdLegsAreSubStatesOfHolding() {
        val f = fsm().apply { drive(HoldEvent(vkl, 90.0)) }
        assertEquals(HoldLeg.ENTRY, f.holdLeg)
        // the leg facts mean nothing outside the hold's sub-states and leave the phase alone
        f.drive(Sensed(Facts(holdOutboundDone = true))); assertEquals(HoldLeg.ENTRY, f.holdLeg)
        f.drive(Sensed(Facts(holdFixReached = true, now = 100.0)))
        assertEquals(HoldLeg.OUTBOUND, f.holdLeg); assertEquals(220.0, f.holdOutUntil)
        f.drive(Sensed(Facts(holdOutboundDone = true))); assertEquals(HoldLeg.INBOUND, f.holdLeg)
        f.drive(Sensed(Facts(holdFixReached = true, now = 400.0))); assertEquals(HoldLeg.OUTBOUND, f.holdLeg); assertEquals(520.0, f.holdOutUntil)
        assertEquals(Phase.HOLDING, f.phase)
        // a collision still wins over a leg change
        f.drive(Sensed(Facts(collided = true, holdOutboundDone = true))); assertEquals(Phase.COLLIDED, f.phase)
    }

    @Test fun generatedDeparturesFollowTheScenarioRateAndCap() {
        val training = Scenario.byId("training"); val peak = Scenario.byId("peak")
        assertTrue(training.departureIntervalAt(0.0) >= 300, "training departs rarely")
        assertTrue(peak.departureIntervalAt(peak.rampMinutes * 60.0) < peak.departureIntervalAt(0.0), "peak ramps up")
        for (sc in Scenario.all.filter { it.departures.isEmpty() && it.id != "live" }) {
            assertTrue(sc.departureIntervalAt(0.0) >= sc.intervalAt(0.0) * 0.9, "${sc.id}: departures no faster than arrivals")
        }
        val sim = Sim(air, Random(5), Scenario.CLASSIC.copy(departureIntervalS = 10.0, maxDepartures = 2), departures = true).apply {
            nextSpawn = 1e9; pilotCalls = false; weatherEnabled = false
        }
        var most = 0
        repeat(1200) { sim.tick(1.0); most = maxOf(most, sim.active().count { it.departure }) }
        assertEquals(2, most, "capped at maxDepartures")
    }

    @Test fun noSpeedRestrictionAndResumeNormalSpeed() {
        assertEquals(listOf(Cmd.NoSpeedRestriction), parseCommands("NSR"))
        assertEquals(listOf(Cmd.ResumeNormalSpeed), parseCommands("RNS"))
        for (t in listOf("no speed restriction", "high speed approved", "speed your discretion"))
            assertEquals(listOf(Cmd.NoSpeedRestriction), parseLine(t, air), t)
        for (t in listOf("resume normal speed", "comply with published speed restrictions"))
            assertEquals(listOf(Cmd.ResumeNormalSpeed), parseLine(t, air), t)
        val sim = sim()
        // below FL100 a plane on its own speed keeps to 250 kt; "no speed restriction" lifts that
        val norm = plane(sim, "THA360", Vec(0.0, -40.0), 9000.0, 360.0).apply { cmdIas = 280.0; ias = 280.0 }
        val free = plane(sim, "THA361", Vec(10.0, -40.0), 9000.0, 360.0).apply { cmdIas = 280.0; ias = 280.0 }
        sim.apply(norm, parseCommands("H360")!!)
        sim.apply(free, parseCommands("H360")!!)
        assertTrue(sim.apply(free, parseCommands("NSR")!!).first.contains("no speed restriction", ignoreCase = true))
        repeat(90) { sim.tick(1.0) }
        assertEquals(250.0, norm.ias, 1.0)
        assertTrue(free.ias > 280, "free ${free.ias}")
        assertEquals(true, free.fsm.speedUnrestricted)
        // a second NSR is refused by the machine; RNS goes back to published speeds
        assertTrue(sim.apply(free, parseCommands("NSR")!!).first.contains("unable", ignoreCase = true))
        sim.apply(free, parseCommands("RNS")!!)
        assertEquals(false, free.fsm.speedUnrestricted)
        repeat(120) { sim.tick(1.0) }
        assertEquals(250.0, free.ias, 1.0)
        // an explicit speed above 250 below FL100 is flown
        sim.apply(norm, parseCommands("S300")!!)
        repeat(90) { sim.tick(1.0) }
        assertEquals(300.0, norm.ias, 1.0)
    }

    @Test fun untimedRunsOutlastTheTimeLimitAndTheReplay() {
        val peak = Scenario.byId("peak")
        val timed = Sim(air, Random(1), peak, timed = true).apply { pilotCalls = false }
        val untimed = Sim(air, Random(1), peak, timed = false).apply { pilotCalls = false }
        repeat((peak.timeLimitMin!! * 60).toInt() + 30) { timed.tick(1.0); untimed.tick(1.0) }
        assertEquals("Time is up", timed.finished)
        assertEquals(null, untimed.finished)
        // the real replay: past its last recorded arrival, an untimed run keeps spawning at the recorded rate
        val real = Scenario.all.first { it.timetable.isNotEmpty() }
        val r = Sim(air, Random(2), real, timed = false).apply { pilotCalls = false }
        val last = real.timetable.maxOf { it.atS }
        repeat(last.toInt() + 5) { r.tick(1.0) }
        val before = r.spawned
        repeat(1800) { r.tick(1.0) }
        assertTrue(r.spawned > before, "generated arrivals after the replay: ${r.spawned - before}")
        assertEquals(null, r.finished)
    }

    // ---- every way onto 32R: each must turn onto the localiser and land ----

    // ---- north flow (14L/14R/15) ----

    @Test fun reciprocalRunways() {
        assertEquals("14L", reciprocal("32R")); assertEquals("14R", reciprocal("32L")); assertEquals("15", reciprocal("33"))
        assertEquals("32R", reciprocal("14L")); assertEquals("33", reciprocal("15"))
    }

    @Test fun northFlowAirspace() {
        val north = air.withFlow(true)
        assertTrue(north.otherFlow); assertFalse(air.otherFlow)
        assertEquals(setOf("14L", "14R", "15"), north.runways.filter { it.active }.map { it.id }.toSet())
        assertEquals(0.7, north.runways.first { it.id == "14R" }.departureShare)
        assertTrue(north.stars.isNotEmpty() && north.stars.all { it.name.endsWith("3K") }, north.stars.map { it.name }.toString())
        assertTrue(air.stars.none { it.name.endsWith("3K") }, "south flow flies only the 3J")
        assertTrue(north.stars.all { it.legs.last().fix.name == "AREBU" })
        for (r in listOf("14L", "14R", "15")) assertNotNull(north.approach(r), r)
    }

    @Test fun northFlowDeparturesFlyTheirSids() {
        val north = air.withFlow(true)
        assertEquals(setOf("14R", "15"), north.sids.map { it.runway }.toSet())
        assertTrue(air.sids.none { it.runway == "14R" || it.runway == "15" }, "south flow keeps the 32/33 SIDs")
        val seed = (1..40).first { Sim(air, Random(it), flowFromWind = true).otherFlow }
        val sim = Sim(air, Random(seed), flowFromWind = true).apply { nextSpawn = 1e9; windKt = 0.0; weatherEnabled = false; pilotCalls = false }
        for ((i, rw) in listOf("14R", "15").withIndex()) {
            val p = sim.spawnDeparture("DEP$i", "A320", rw, 300.0)!!
            assertEquals(rw, p.sid?.runway, "a north-flow SID off $rw")
        }
    }

    @Test fun flowFollowsTheSessionWind() {
        val flows = (1..40).map { seed -> Sim(air, Random(seed), flowFromWind = true) }
        assertTrue(flows.any { it.otherFlow } && flows.any { !it.otherFlow })
        for (s in flows) {
            assertEquals(s.otherFlow, s.air.otherFlow)
            assertTrue(s.tailwindKt() <= 0.0, "into the wind: from ${s.windFrom}")
        }
        assertFalse(Sim(air, Random(1)).otherFlow, "without flowFromWind it stays south")
    }

    @Test fun northFlowArrivalsLand() {
        val seed = (1..40).first { Sim(air, Random(it), flowFromWind = true).otherFlow }
        for (s in Sim(air, Random(seed), flowFromWind = true).air.stars) for (rw in listOf("14L", "14R", "15")) {
            val sim = Sim(air, Random(seed), flowFromWind = true).apply { nextSpawn = 1e9; windKt = 0.0; windDrifts = false; weatherEnabled = false; readbackErrorRate = 0.0; pilotCalls = false }
            val st = sim.air.stars.first { it.name == s.name }
            val end = st.legs.last().fix; val prev = st.legs[st.legs.lastIndex - 1].fix
            val back = (prev.pos - end.pos).let { d -> Vec(d.x / d.len(), d.y / d.len()) }
            val p = Plane("N${st.entry.name}", "x", sim.air.types.getValue("A320"), Vec(end.pos.x + back.x * 10, end.pos.y + back.y * 10), 6000.0,
                (end.pos - prev.pos).bearing(), 230.0, st).also { sim.planes += it; it.fsm.process(DirectEvent(end, st.legs.lastIndex)); it.viaStar = true }
            val (reply, _) = sim.apply(p, parseCommands("ILS $rw")!!)
            assertTrue(reply.contains("cleared ILS", ignoreCase = true), "${st.name} $rw: $reply")
            val phases = mutableListOf(p.phase)
            repeat(3600) {
                if (p.phase.terminal) return@repeat
                sim.tick(1.0)
                if (phases.last() != p.phase) phases += p.phase
                if (p.phase == Phase.ON_GLIDESLOPE) sim.apply(p, parseCommands("HO")!!)
            }
            assertEquals(Phase.LANDED, p.phase, "${st.name} ILS $rw: phases $phases, ${sim.renderScope(1)}")
            assertEquals(rw, p.fsm.rwy?.id)
        }
    }

    private fun landsOn32R(sim: Sim, p: Plane, what: String, maxS: Int = 3600) {
        val phases = mutableListOf(p.phase)
        repeat(maxS) {
            if (p.phase.terminal) return@repeat
            sim.tick(1.0)
            if (phases.last() != p.phase) phases += p.phase
            if (p.phase == Phase.ON_GLIDESLOPE && !p.ai) sim.apply(p, parseCommands("HO")!!)
        }
        assertEquals(Phase.LANDED, p.phase, "$what: phases $phases, ${sim.renderScope(1)}")
        assertSame(r32r, p.fsm.rwy, "$what: landed on ${p.fsm.rwy?.id}")
    }

    private fun wind(sim: Sim, kt: Double) = sim.apply { windKt = kt; windFrom = 240.0 }

    /** Ten miles before the STAR's clearance limit, on the STAR's last leg, descending via the STAR. */
    private fun onStarNearEnd(sim: Sim, cs: String, s: Star = star): Plane {
        val end = s.legs.last().fix; val prev = s.legs[s.legs.lastIndex - 1].fix
        val back = (prev.pos - end.pos).let { d -> Vec(d.x / d.len(), d.y / d.len()) }
        return Plane(cs, "x", air.types.getValue("A320"), Vec(end.pos.x + back.x * 10, end.pos.y + back.y * 10), 7000.0,
            (end.pos - prev.pos).bearing(), 230.0, s).also {
            sim.planes += it; it.fsm.process(DirectEvent(end, s.legs.lastIndex)); it.viaStar = true
        }
    }

    @Test fun path32rOnTheStar() {
        for (kt in listOf(0.0, 15.0)) for (s in air.stars) {
            val sim = wind(sim(), kt)
            val p = onStarNearEnd(sim, "A${s.entry.name}", s)
            sim.apply(p, parseCommands("ILS 32R")!!)
            landsOn32R(sim, p, "(a) ${s.name} wind $kt")
        }
    }

    @Test fun path32rViaMotka() {
        for (kt in listOf(0.0, 15.0)) {
            val sim = wind(sim(), kt)
            val p = onStarNearEnd(sim, "B1")
            assertTrue(sim.apply(p, parseCommands("ILS 32R VIA MOTKA")!!).first.contains("via MOTKA"))
            landsOn32R(sim, p, "(b) on the STAR, wind $kt")
            val m = air.fix("MOTKA")!!
            val sim2 = wind(sim(), kt)
            val v = plane(sim2, "B3", Vec(m.pos.x + 10, m.pos.y - 4), 6000.0, 290.0, ias = 230.0)
            sim2.apply(v, parseCommands("ILS 32R VIA MOTKA")!!)
            landsOn32R(sim2, v, "(b) vectored, wind $kt")
        }
    }

    @Test fun path32rDirectMotkaThenIls() {
        val m = air.fix("MOTKA")!!
        for (kt in listOf(0.0, 15.0)) for (late in listOf(false, true)) {
            val sim = wind(sim(), kt)
            val p = plane(sim, "C1", Vec(m.pos.x + 12, m.pos.y - 3), 6000.0, 280.0, ias = 230.0)
            sim.apply(p, parseCommands("DCT MOTKA")!!)
            // cleared while still on the direct, or only once at MOTKA (then on its own heading)
            if (late) repeat(600) { if (p.phase == Phase.DIRECT) sim.tick(1.0) }
            sim.apply(p, parseCommands("ILS 32R")!!)
            landsOn32R(sim, p, "(c) late=$late wind $kt")
        }
    }

    @Test fun path32rVectorsToMotkaThenIls() {
        val m = air.fix("MOTKA")!!
        for (kt in listOf(0.0, 15.0)) for (off in listOf(-6.0, 6.0)) {
            val sim = wind(sim(), kt)
            val start = Vec(m.pos.x + off, m.pos.y - 8)
            val p = plane(sim, "D1", start, 6000.0, (m.pos - start).bearing(), ias = 220.0)
            sim.apply(p, parseCommands("ILS 32R")!!)
            landsOn32R(sim, p, "(d) offset $off wind $kt")
        }
    }

    @Test fun path32rFromTheHold() {
        for (kt in listOf(0.0, 15.0)) for (fix in listOf("KARBO", "MOTKA")) {
            val sim = wind(sim(), kt)
            val f = air.fix(fix)!!
            val p = plane(sim, "E1", Vec(f.pos.x + 5, f.pos.y + 2), 6000.0, 250.0, ias = 220.0)
            sim.apply(p, parseCommands("HOLD $fix")!!)
            repeat(400) { sim.tick(1.0) }
            assertEquals(Phase.HOLDING, p.phase)
            sim.apply(p, parseCommands("ILS 32R")!!)
            landsOn32R(sim, p, "(e) hold $fix wind $kt")
        }
    }

    @Test fun path32rAiApproach() {
        for (kt in listOf(0.0, 15.0)) for (s in air.stars.filter { it.runway == "32R" }) {
            val sim = wind(sim(), kt)
            val p = onStarNearEnd(sim, "F${s.entry.name}", s)
            p.fsm.process(AssignEvent(Owner.AI_APPROACH))
            assertEquals("32R", p.expectedRunway)
            landsOn32R(sim, p, "(f) ${s.name} wind $kt")
        }
    }

    // ---- visual approach ----

    @Test fun parsesVisualApproach() {
        assertEquals(listOf(Cmd.Visual("32L")), parseCommands("VIS 32L"))
        assertEquals(listOf(Cmd.Visual("32L")), parseCommands("VIS32L"))
        assertEquals(listOf(Cmd.Visual("32L")), parseLine("cleared visual approach runway 32L", air))
        assertEquals(listOf(Cmd.Visual("32R")), parseLine("cleared visual 32R", air))
        assertEquals(listOf(Cmd.Report(ReportKind.FIELD_IN_SIGHT)), parseLine("report field in sight", air))
        assertEquals(listOf(Cmd.Report(ReportKind.FIELD_IN_SIGHT)), parseCommands("?F"))
    }

    @Test fun visualOnlyWithTheFieldInSight() {
        val sim = sim()
        // 40 NM out: can't see the field yet
        val far = plane(sim, "V1", Vec(28.0, -28.0), 9000.0, 315.0)
        assertEquals("Negative, field not in sight, ${Phrase.callsign(far)}", sim.apply(far, parseCommands("VIS 32L")!!).first)
        assertEquals(Phase.VECTORED, far.phase)
        // asked to report it: says so once it can see it
        assertTrue(sim.apply(far, parseCommands("?F")!!).first.contains("negative, field not in sight, will report"))
        sim.pilotCalls = true
        var call: String? = null
        repeat(900) { if (call == null) sim.tick(1.0).filterIsInstance<Event.PilotCall>().firstOrNull { it.plane === far && "field in sight" in it.text }?.let { call = it.text } }
        assertNotNull(call, "reported field in sight")
        assertTrue(far.pos.len() <= VISUAL_RANGE_NM + 0.5)
        assertTrue(sim.apply(far, parseCommands("VIS 32L")!!).first.startsWith("Cleared visual approach runway tree two left"))
        assertEquals(Phase.VISUAL, far.phase)
        // a storm cell over the field: no visual conditions
        val wx = sim().apply { weather += WeatherCell(Vec(0.0, 0.0), 5.0, List(8) { 1.0 }) }
        val near = plane(wx, "V2", Vec(8.0, -8.0), 5000.0, 315.0)
        assertTrue(wx.apply(near, parseCommands("VIS 32L")!!).first.startsWith("Negative, field not in sight"))
    }

    private fun flyVisual(sim: Sim, p: Plane, rwy: Runway, what: String) {
        assertTrue(sim.apply(p, parseCommands("VIS ${rwy.id}")!!).first.startsWith("Cleared visual approach"), what)
        assertEquals(Phase.VISUAL, p.phase, what)
        val phases = mutableListOf(p.phase)
        var prevAlt = p.alt
        var joinedAt: Double? = null
        repeat(1200) {
            if (p.phase.terminal) return@repeat
            sim.tick(1.0)
            if (phases.last() != p.phase) {
                if (p.phase == Phase.ON_GLIDESLOPE) joinedAt = p.ilsGeometry(rwy).first
                phases += p.phase
            }
            assertTrue(p.alt <= prevAlt + 1, "$what: climbed in ${p.phase}"); prevAlt = p.alt
            if (p.phase == Phase.ON_GLIDESLOPE) sim.apply(p, parseCommands("HO")!!)
        }
        assertEquals(Phase.LANDED, p.phase, "$what: $phases ${sim.renderScope(1)}")
        assertSame(rwy, p.fsm.rwy)
        assertEquals(listOf(Phase.VISUAL, Phase.ON_GLIDESLOPE, Phase.HANDED_OFF, Phase.LANDED), phases, what)
        assertTrue(joinedAt!! in VISUAL_JOIN_MIN_NM - 1.5..VISUAL_JOIN_MAX_NM + 1, "$what: joined final at $joinedAt NM")
    }

    @Test fun visualStraightInAndWithABaseTurn() {
        for (rwy in listOf(r32l, r32r)) {
            // straight in: lined up 12 NM out, high-ish
            val sim = sim()
            val p = plane(sim, "S${rwy.id}", rwy.thr + unit(rwy.course + 180).let { Vec(it.x * 12, it.y * 12) }, 4500.0, rwy.course, ias = 220.0)
            flyVisual(sim, p, rwy, "straight-in ${rwy.id}")
            // base: abeam the field on a right downwind, 6 NM east of the centreline
            val s2 = sim()
            val side = unit(rwy.course + 90)
            val start = rwy.thr + Vec(side.x * 6, side.y * 6)
            val q = plane(s2, "B${rwy.id}", start, 3000.0, norm360(rwy.course + 180), ias = 210.0)
            flyVisual(s2, q, rwy, "downwind ${rwy.id}")
        }
    }

    @Test fun visualKeepsWakeAndOccupancyChecks() {
        val sim = sim()
        // a heavy just ahead on the same final: the follower on the visual goes around for wake or the occupied runway
        val lead = plane(sim, "HVY1", r32l.thr + unit(r32l.course + 180).let { Vec(it.x * 4, it.y * 4) }, 1300.0, r32l.course, type = "A330", ias = 160.0)
        sim.apply(lead, parseCommands("H${r32l.course.toInt()} ILS 32L")!!)
        val p = plane(sim, "LT1", r32l.thr + unit(r32l.course + 180).let { Vec(it.x * 6.5, it.y * 6.5) }, 2100.0, r32l.course, ias = 180.0)
        sim.apply(p, parseCommands("VIS 32L")!!)
        var ga = false
        repeat(600) { if (!p.phase.terminal) { sim.tick(1.0); if (p.phase == Phase.GO_AROUND) ga = true } }
        assertTrue(ga, "go-around for ${p.fsm.goAroundReason}")
        assertTrue(p.fsm.goAroundReason in setOf("wake turbulence", "runway occupied"), p.fsm.goAroundReason)
    }

    @Test fun visualCancelledByVectors() {
        val sim = sim()
        val p = plane(sim, "C1", Vec(8.0, -8.0), 4000.0, 315.0)
        sim.apply(p, parseCommands("VIS 32L")!!)
        assertEquals(Phase.VISUAL, p.phase)
        assertTrue(sim.apply(p, parseCommands("A50")!!).first.contains("unable on a visual approach", ignoreCase = true))
        sim.apply(p, parseCommands("H090")!!)
        assertEquals(Phase.VECTORED, p.phase); assertNull(p.fsm.rwy)
    }

    @Test fun ilsClearanceOnANonInterceptingHeadingAsksForVectors() {
        val s = sim().apply { pilotCalls = true }
        val r = air.runway("32R")!!
        val out = unit(r.course + 180); val side = unit(r.course + 90)
        val start = r.thr + Vec(out.x * 15 + side.x * 5, out.y * 15 + side.y * 5)
        // 30° towards the centreline: meets it; parallel to the course: never does
        val good = plane(s, "G1", start, 4000.0, norm360(r.course - 30))
        val bad = plane(s, "B1", start - Vec(side.x * 10, side.y * 10), 4000.0, r.course) // far from G1: no TCAS
        assertTrue(s.headingMeetsLocaliser(good, r)); assertFalse(s.headingMeetsLocaliser(bad, r))
        s.apply(good, parseCommands("ILS32R")!!); s.apply(bad, parseCommands("ILS32R")!!)
        val calls = (1..3).flatMap { s.tick(1.0) }.filterIsInstance<Event.PilotCall>()
        assertTrue(calls.any { it.plane === bad && "request vectors" in it.text }, calls.joinToString { it.text })
        assertTrue(calls.none { it.plane === good && "request vectors" in it.text })
    }
}
