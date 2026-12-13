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
        val sim = Sim(air, Random(2)).apply { nextSpawn = 1e9; windKt = 0.0; windDrifts = false; weatherEnabled = false; pilotCalls = false }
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
}
