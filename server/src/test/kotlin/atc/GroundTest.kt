package atc

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GroundTest {
    private val air = Airspace.load()
    private val g = Ground.load(air)!!

    @Test fun graphLoadsAndEveryExitReachesBothTerminals() {
        assertTrue(g.pos.size > 1000 && g.stands.size > 100)
        assertTrue(g.stands.any { it.terminal == "T1" } && g.stands.any { it.terminal == "klia2" })
        assertTrue(g.def.attribution.contains("OpenStreetMap"))
        for (r in air.runways.filter { it.active }) {
            val exits = g.exits(r)
            assertTrue(exits.isNotEmpty(), "no exits on ${r.id}")
            for (term in listOf("T1", "klia2")) {
                val stand = g.stands.first { it.terminal == term }
                for ((e, _) in exits) assertNotNull(g.path(e, stand.node), "${r.id} exit $e → ${stand.ref}")
            }
        }
        assertEquals("klia2", g.terminalFor("AXM123")); assertEquals("T1", g.terminalFor("MAS1"))
    }

    @Test fun aLandedAircraftTaxisToItsStand() {
        val sim = quietSim(air)
        val r = air.runways.first { it.id == "32R" }
        val p = Plane("AXM7", "Red Cap", air.types.getValue("A320"), r.thr, 0.0, r.course, 140.0, air.stars.first())
        sim.planes += p
        // landed through the machine first: the ground region only rolls out after the flight region has landed
        listOf(HeadingEvent, IlsEvent(r), Sensed(Facts(locCapture = true, inInterceptZone = true)), Sensed(Facts(gsCapture = true)), Sensed(Facts(atThreshold = true)))
            .forEach { p.fsm.process(it) }
        assertEquals(Phase.LANDED, p.phase)
        assertTrue(sim.startGround(p, r))
        val m = p.ground!!
        assertEquals("klia2", m.stand.terminal)
        var rollout = 0
        repeat(3600) { sim.tick(1.0); if (m.stage == GroundStage.ROLLOUT) rollout++ }
        assertTrue(rollout in 30..120, "rollout $rollout s")
        assertTrue(m.vacated)
        assertTrue(m.stage == GroundStage.PARKED || m.stage == GroundStage.GONE, "stage ${m.stage}")
        assertTrue(m.stage == GroundStage.GONE || (p.pos - m.stand.pos).len() < 0.01)
    }

    private fun quietSim(air: Airspace, seed: Int = 2) =
        Sim(air, Random(seed)).apply { nextSpawn = 1e9; windKt = 0.0; windDrifts = false; weatherEnabled = false; pilotCalls = false }

    /** An arrival landed on [r] that has just reached its exit at [path]'s first point and taxis along the rest. */
    private fun taxiingIn(sim: Sim, cs: String, r: Runway, path: List<Vec>): Plane {
        val p = Plane(cs, "x", sim.air.types.getValue("A320"), path.first(), r.elevationFt.toDouble(), r.course, 25.0, sim.air.stars.first())
        listOf(HeadingEvent, IlsEvent(r), Sensed(Facts(locCapture = true, inInterceptZone = true)), Sensed(Facts(gsCapture = true)),
            Sensed(Facts(atThreshold = true)), TouchdownEvent, ExitReachedEvent).forEach { p.fsm.process(it) }
        p.ground = GroundMove(p.fsm, r, 0.0, ArrayDeque(path.drop(1)), g.stands.first())
        assertEquals(GroundStage.TAXI_IN, p.ground!!.stage)
        sim.planes += p
        return p
    }

    @Test fun arrivalsTaxiingHeadOnPassEachOther() {
        val sim = quietSim(air)
        val r = air.runways.first { it.id == "32R" }
        // the same taxiway, half a mile beside the runway, in opposite directions
        val side = unit(r.course + 90).let { Vec(it.x * 0.5, it.y * 0.5) }; val u = unit(r.course)
        val a = r.thr + side; val b = a + Vec(u.x * 0.5, u.y * 0.5)
        val one = taxiingIn(sim, "AXM1", r, listOf(a, b)); val two = taxiingIn(sim, "AXM2", r, listOf(b, a))
        repeat(200) { sim.tick(1.0) }
        for (p in listOf(one, two)) assertTrue(p.ground!!.stage != GroundStage.TAXI_IN, "${p.callsign} still taxiing at ${p.pos}")
    }

    @Test fun anArrivalOnTheRunwayVacatesBehindStoppedTraffic() {
        val sim = quietSim(air)
        val r = air.runways.first { it.id == "32R" }
        val out = unit(r.course + 90); val u = unit(r.course)
        val exit = r.thr + Vec(u.x, u.y)
        val beside = { nm: Double -> exit + Vec(out.x * nm, out.y * nm) }
        // stopped 0.07 NM off the centreline, right ahead of the one turning off
        val ahead = taxiingIn(sim, "AXM1", r, listOf(beside(0.07), beside(0.07)))
        sim.tick(1.0); sim.tick(1.0)
        assertEquals(GroundStage.PARKED, ahead.ground!!.stage)
        val p = taxiingIn(sim, "AXM2", r, listOf(exit, beside(0.5)))
        sim.runwayBusyUntil[r.id] = Double.MAX_VALUE
        repeat(20) { sim.tick(1.0) }
        assertEquals(GroundStage.PARKED, ahead.ground!!.stage)
        assertTrue(p.ground!!.vacated)
        assertTrue(!sim.runwayBusy(r), "the runway is free once the arrival is clear of it")
    }

    @Test fun everyArrivalInAStreamGetsOffTheRunwayAndToItsStand() {
        // Changi 20C: the taxi routes from its exits meet head-on, which used to lock two arrivals and the runway for good
        val sin = Airspace.load("WSSS").withFlow(true)
        val r = sin.runway("20C")!!
        for (seed in 1..5) {
            val sim = quietSim(sin, seed)
            val landed = (1..8).map { i ->
                val p = Plane("SIA$i", "Singapore", sin.types.getValue(if (i % 2 == 0) "A330" else "B738"), r.thr, 0.0, r.course, 140.0, sin.stars.first())
                listOf(HeadingEvent, IlsEvent(r), Sensed(Facts(locCapture = true, inInterceptZone = true)), Sensed(Facts(gsCapture = true)), Sensed(Facts(atThreshold = true)))
                    .forEach { p.fsm.process(it) }
                sim.planes += p
                assertTrue(sim.startGround(p, r))
                repeat(125) { sim.tick(1.0) }
                assertTrue(p.ground!!.vacated, "seed $seed: ${p.callsign} still on the runway at ${p.pos}")
                p
            }
            repeat(3600) { sim.tick(1.0) }
            for (p in landed) assertTrue(p.ground!!.stage == GroundStage.PARKED || p.ground!!.stage == GroundStage.GONE, "seed $seed: ${p.callsign} ${p.ground!!.stage} at ${p.pos}")
        }
    }

    /** Seconds from touchdown until [r] is free again. */
    private fun occupancy(air: Airspace, r: Runway, type: TypeDef, seed: Int): Int {
        val sim = quietSim(air, seed)
        val p = Plane("SIA1", "Singapore", type, r.thr, 0.0, r.course, 140.0, air.stars.first())
        listOf(HeadingEvent, IlsEvent(r), Sensed(Facts(locCapture = true, inInterceptZone = true)), Sensed(Facts(gsCapture = true)), Sensed(Facts(atThreshold = true)))
            .forEach { p.fsm.process(it) }
        sim.planes += p
        assertTrue(sim.startGround(p, r))
        sim.runwayBusyUntil[r.id] = Double.MAX_VALUE
        var t = 0
        while (sim.runwayBusy(r) && t < 600) { sim.tick(1.0); t++ }
        return t
    }

    @Test fun aLandingFreesTheRunwayInAboutAMinute() {
        // Changi 02C: the rapid exits were taken at 18 kt, 85 s on the runway, and arrivals 4 NM behind went around
        val sin = Airspace.load("WSSS")
        for (seed in 1..5) {
            val t = occupancy(sin, sin.runway("02C")!!, sin.types.getValue("B738"), seed)
            assertTrue(t in 35..60, "02C: $t s")
        }
        for (a in Airspace.airports) for (other in listOf(false, true)) {
            val air = Airspace.load(a.icao).withFlow(other)
            for (r in air.runways.filter { it.active }) for (heavy in listOf(false, true)) {
                val type = air.types.values.first { it.heavy == heavy }
                // Domodedovo 13L/31R: every landing rolls to the far end
                val endOnly = air.ground!!.let { g -> g.exits(r).none { it.second in 0.9..g.lengthNm(r) - 0.3 } }
                for (seed in 1..3) {
                    val t = occupancy(air, r, type, seed)
                    // Suvarnabhumi 19 has no forward exit for a heavy before the far end
                    assertTrue(t <= if (heavy || endOnly) 105 else 80, "${a.icao} ${r.id} ${type.code}: $t s")
                }
            }
        }
    }

    @Test fun aLandingStreamNeverBlocksTheRunwayAtAnyAirport() {
        for (a in Airspace.airports) for (other in listOf(false, true)) {
            val air = Airspace.load(a.icao).withFlow(other)
            val types = air.types.values.toList()
            for (r in air.runways.filter { it.active }) {
                val sim = quietSim(air)
                val landed = (1..8).map { i ->
                    val p = Plane("SIA$i", "Singapore", types[i % types.size], r.thr, 0.0, r.course, 140.0, air.stars.first())
                    listOf(HeadingEvent, IlsEvent(r), Sensed(Facts(locCapture = true, inInterceptZone = true)), Sensed(Facts(gsCapture = true)), Sensed(Facts(atThreshold = true)))
                        .forEach { p.fsm.process(it) }
                    sim.planes += p
                    assertTrue(sim.startGround(p, r))
                    repeat(110) { sim.tick(1.0) }
                    assertTrue(p.ground!!.vacated, "${a.icao} ${r.id}: ${p.callsign} still on the runway at ${p.pos}")
                    p
                }
                repeat(3600) { sim.tick(1.0) }
                for (p in landed) assertTrue(p.ground!!.stage == GroundStage.PARKED || p.ground!!.stage == GroundStage.GONE, "${a.icao} ${r.id}: ${p.callsign} ${p.ground!!.stage} at ${p.pos}")
            }
        }
    }

    @Test fun anArrivalLeavesForwardNotBackAlongAnOppositeRapidExit() {
        val r = air.runways.first { it.id == "32R" }
        for (st in g.stands) for (roll in listOf(0.9, 1.25)) {
            val (along, nodes) = g.arrivalRoute(r, roll, st.node)!!
            assertTrue(along >= roll && g.exitAngle(r, nodes) <= 100, "${st.ref}: exit at $along NM, ${g.exitAngle(r, nodes)} degrees")
        }
    }
}
