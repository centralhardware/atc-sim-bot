package atc

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ScenarioTest {
    private val air = Airspace.load()

    @Test fun allScenarioFilesLoadAndValidate() {
        val ids = Scenario.all.map { it.id }
        assertTrue(ids.containsAll(listOf("training", "quiet", "peak", "storm", "emergency", "endless", "real_kul_peak")), ids.toString())
        assertEquals(ids.size, ids.toSet().size)
        assertFailsWith<IllegalArgumentException> { Scenario.parse("""{"id":"x","name":"x","description":"","spawnIntervalStartS":1}""") }
        // unknown keys are an error, so a typo in a scenario file can't silently do nothing
        assertFailsWith<Exception> { Scenario.parse("""{"id":"x","name":"x","description":"","spawnIntervalStartS":60,"maxTrafic":3}""") }
    }

    private fun run(sc: Scenario, minutes: Int, seed: Int = 1): Pair<Sim, Int> {
        val sim = Sim(air, Random(seed), sc).apply { readbackErrorRate = 0.0; pilotCalls = false }
        var maxActive = 0
        repeat(minutes * 60) { sim.tick(1.0); maxActive = maxOf(maxActive, sim.active().size) }
        return sim to maxActive
    }

    @Test fun spawnRateAndMaxAreRespected() {
        // 10 minutes at a fixed 120 s with no jitter: 5 or 6 arrivals (one at t=0)
        val steady = Scenario("t", "t", "", spawnIntervalStartS = 120.0, spawnJitter = 0.0, maxTraffic = 30, weatherCells = 0)
        val (s1, _) = run(steady, 10)
        assertTrue(s1.spawned in 5..6, "spawned ${s1.spawned}")
        // a tight cap is never exceeded
        val capped = Scenario("c", "c", "", spawnIntervalStartS = 15.0, spawnJitter = 0.0, maxTraffic = 3, weatherCells = 0)
        val (_, max) = run(capped, 15)
        assertTrue(max <= 3, "max $max")
        // ramps: the interval moves from start to end over the ramp
        val ramp = Scenario("r", "r", "", spawnIntervalStartS = 200.0, spawnIntervalEndS = 50.0, rampMinutes = 10.0)
        assertEquals(200.0, ramp.intervalAt(0.0)); assertEquals(125.0, ramp.intervalAt(300.0)); assertEquals(50.0, ramp.intervalAt(3600.0))
    }

    @Test fun trainingEndsAfterItsArrivalsAndPeakHasATimeLimit() {
        val training = Scenario.byId("training")
        val (sim, _) = run(training, 15)
        assertTrue(sim.spawned <= 3)
        assertEquals(0.0, sim.readbackErrorRate)
        val peak = Scenario.byId("peak")
        val (p, _) = run(peak, 21)
        assertEquals("Time is up", p.finished)
        assertTrue(p.spawned >= 12, "peak spawned ${p.spawned}")
    }

    @Test fun guaranteedEmergency() {
        val (sim, _) = run(Scenario.byId("emergency").copy(spawnIntervalStartS = 60.0), 8)
        assertTrue(sim.planes.any { it.emergency != null })
    }

    @Test fun timetableReplaysRealArrivals() {
        val entry = air.stars.first().entry.name
        val sc = Scenario("real", "real", "", spawnIntervalStartS = 60.0, weatherCells = 0, timetable = listOf(
            TimetableEntry(0.0, "MAS1", "A333", "WSSS", entry), TimetableEntry(90.0, "XYZ12", "B38M", "", entry),
        ))
        val (sim, _) = run(sc, 3)
        assertEquals(listOf("MAS1", "XYZ12"), sim.planes.map { it.callsign })
        assertTrue(sim.planes[0].type.heavy); assertEquals("A333", sim.planes[0].type.code)
        assertEquals("X-ray Yankee Zulu", sim.planes[1].telephony)
    }

    @Test fun departuresClimbOutAndScoreWhenHigh() {
        val sc = Scenario("d", "d", "", spawnIntervalStartS = 9999.0, weatherCells = 0, departureIntervalS = 60.0)
        val sim = Sim(air, Random(2), sc, departures = true).apply { readbackErrorRate = 0.0; pilotCalls = false; nextSpawn = 1e9 }
        repeat(40) { sim.tick(1.0) }
        val d = sim.planes.first { it.departure }
        // from its stand: taxi out and take off
        var t = 0
        while (d.taxiOut != null && t < 1500) { sim.tick(1.0); t++ }
        assertEquals(Phase.DEPARTING, d.phase, "airborne after $t s")
        repeat(240) { sim.tick(1.0) }
        assertEquals(5000.0, d.alt, 1.0) // stops at the initial altitude until ATC climbs it
        sim.apply(d, parseCommands("FL150")!!)
        repeat(1500) { sim.tick(1.0) }
        assertEquals(Phase.LEFT_SECTOR, d.phase)
        assertTrue(sim.departed >= 1)
        // without the option there are none
        val none = Sim(air, Random(2), sc).apply { nextSpawn = 1e9 }
        repeat(200) { none.tick(1.0) }
        assertTrue(none.planes.none { it.departure })
    }

    @Test fun flightNumbersFollowTheAirlinePattern() {
        val sim = Sim(air, Random(5))
        val mas = air.def.airlines.first { it.icao == "MAS" }
        val nums = List(400) { sim.newCallsign(mas).removePrefix("MAS") }
        val lengths = nums.map { it.takeWhile(Char::isDigit).length }
        assertTrue(lengths.count { it == 3 } > lengths.count { it == 4 } && lengths.count { it == 4 } > 0, lengths.groupingBy { it }.eachCount().toString())
        assertTrue(lengths.any { it <= 2 })
        val axm = air.def.airlines.first { it.icao == "AXM" }
        assertTrue(List(400) { sim.newCallsign(axm) }.any { it.last().isLetter() })
        assertEquals("tree seven zero", Phrase.flightNumber("370"))
        assertEquals("six eight kilo", Phrase.flightNumber("68K"))
    }

    @Test fun acknowledgements() {
        assertEquals(listOf(Cmd.Ack(AckKind.ROGER)), parseCommands("R"))
        assertEquals(listOf(Cmd.Ack(AckKind.NEGATIVE), Cmd.Altitude(3000)), parseCommands("NEG A30"))
        assertEquals(listOf(Cmd.Ack(AckKind.ROGER)), parseLine("roger", air))
        assertEquals(listOf(Cmd.Ack(AckKind.AFFIRM)), parseLine("affirmative", air))
        assertEquals(listOf(Cmd.Ack(AckKind.CORRECT)), parseLine("correct", air))
        assertEquals(listOf(Cmd.Ack(AckKind.NEGATIVE), Cmd.Altitude(3000)), parseLine("negative, descend 3000", air))
        assertEquals(listOf(Cmd.Deviation(false)), parseLine("negative deviation", air))

        val sc = Scenario("a", "a", "", spawnIntervalStartS = 9999.0, weatherCells = 0, unackedReportPenalty = 2)
        val sim = Sim(air, Random(3), sc).apply { pilotCalls = false }
        sim.tick(1.0)
        val p = sim.planes.first()
        // roger: no readback, no state change, clears the pending call
        p.pendingReportAt = sim.simTime
        val alt = p.cmdAlt
        assertEquals("", sim.apply(p, listOf(Cmd.Ack(AckKind.ROGER))).first)
        assertEquals(alt, p.cmdAlt); assertEquals(null, p.pendingReportAt)
        // an unanswered call costs the scenario's penalty once
        val before = sim.score
        p.pendingReportAt = sim.simTime
        repeat(70) { sim.tick(1.0) }
        assertEquals(before - 2, sim.score)
        // a wrong readback corrected with "negative, ..." is flown correctly
        sim.apply(p, listOf(Cmd.Heading(270, null)))
        sim.readbackErrorRate = 1.0
        sim.apply(p, listOf(Cmd.Altitude(8000)))
        assertTrue(p.cmdAlt != 8000.0 && p.misheard != null)
        assertTrue(sim.apply(p, listOf(Cmd.Ack(AckKind.NEGATIVE))).first.startsWith("Say again level"))
        val (r, _) = sim.apply(p, listOf(Cmd.Ack(AckKind.NEGATIVE), Cmd.Altitude(8000)))
        assertEquals(8000.0, p.cmdAlt); assertEquals(null, p.misheard)
        assertTrue(r.contains("eight thousand"), r)
    }

    @Test fun realTrafficVariesPerSeed() {
        val sc = Scenario.byId("real_kul_peak")
        assertEquals(sc.timetable, sc.sessionTimetable(0, air))
        val n = sc.timetable.size
        for (seed in 1L..30L) {
            val t = sc.sessionTimetable(seed, air)
            assertTrue(t.size in (n * 0.9).toInt()..(n * 1.1 + 0.999).toInt(), "seed $seed: ${t.size} vs $n")
            assertEquals(t.size, t.map { it.callsign }.toSet().size)
            assertTrue(t.all { e -> air.stars.any { it.entry.name == e.entryFix } })
        }
        assertEquals(sc.sessionTimetable(42, air), sc.sessionTimetable(42, air))
        assertTrue(sc.sessionTimetable(42, air) != sc.sessionTimetable(43, air))
        // the same seed spawns the same traffic in the sim
        fun spawned(seed: Long) = Sim(air, Random(1), sc, seed = seed).apply { pilotCalls = false }.also { s -> repeat(900) { s.tick(1.0) } }.planes.map { it.callsign }
        assertEquals(spawned(7), spawned(7))
    }

    @Test fun descendViaStar() {
        assertEquals(listOf(Cmd.DescendVia()), parseCommands("DVS"))
        assertEquals(listOf(Cmd.DescendVia(7000, 250)), parseCommands("DVS S250 A70"))
        assertEquals(listOf(Cmd.DescendVia(), Cmd.Heading(270, null)), parseCommands("DVS H270"))
        assertEquals(listOf(Cmd.DescendVia()), parseLine("descend via star", air))
        assertEquals(listOf(Cmd.DescendVia()), parseLine("descend via puger 3 juliett arrival", air))
        assertEquals(listOf(Cmd.DescendVia(7000)), parseLine("descend via star to 7000", air))
        assertEquals(listOf(Cmd.DescendVia(null, 250)), parseLine("descend via star, except maintain 250 knots", air))
        assertEquals(listOf(Cmd.DescendVia(7000)), parseLine("descend via star except not below 7000 feet", air))

        val sc = Scenario("v", "v", "", spawnIntervalStartS = 9999.0, weatherCells = 0)
        val sim = Sim(air, Random(4), sc).apply { pilotCalls = false; readbackErrorRate = 0.0 }
        sim.tick(1.0)
        val p = sim.planes.first()
        val entryAlt = p.alt
        repeat(240) { sim.tick(1.0) }
        assertEquals(entryAlt, p.alt, 1.0)   // no descent before the clearance
        assertEquals(entryAlt, p.cmdAlt, 1.0)
        val (r, _) = sim.apply(p, listOf(Cmd.DescendVia(floorFt = 15000)))
        assertTrue(r.startsWith("Descending via the "), r)
        repeat(900) { sim.tick(1.0) }
        val firstConstraint = p.fsm.star.legs.mapNotNull { it.altFt }.first().toDouble()
        assertTrue(p.alt < entryAlt - 1000 || entryAlt <= firstConstraint, "alt ${p.alt}")
        assertTrue(p.alt >= 15000 - 50, "below floor ${p.alt}")
        // an explicit level cancels it; resume STAR is lateral only
        sim.apply(p, listOf(Cmd.Altitude(16000)))
        assertTrue(!p.viaStar)
        // the training scenario issues it automatically
        val t = Sim(air, Random(4), Scenario.byId("training")).apply { pilotCalls = false }
        t.tick(1.0)
        assertTrue(t.planes.first().viaStar)
    }

    @Test fun pilotsAskForDescentOnTheStar() {
        val sc = Scenario("v", "v", "", spawnIntervalStartS = 9999.0, weatherCells = 0)
        val sim = Sim(air, Random(4), sc).apply { readbackErrorRate = 0.0 }
        val calls = mutableListOf<String>()
        repeat(1500) { sim.tick(1.0).filterIsInstance<Event.PilotCall>().forEach { calls += it.text } }
        assertTrue(calls.any { it.endsWith("request descent") }, calls.toString())
    }
}
