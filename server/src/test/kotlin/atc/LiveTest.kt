package atc

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveTest {
    private val air = Airspace.load()
    private val snap = LiveParse.adsb(LiveTest::class.java.getResource("/adsb_snapshot.json")!!.readText())
    private val traffic = LiveTraffic(air)

    private fun ac(cs: String) = snap.aircraft.first { it.callsign == cs }

    @Test fun classifiesTheRecordedFeed() {
        assertTrue(snap.aircraft.size > 30)
        // descending towards KUL
        assertTrue(traffic.isArrival(ac("MAS1447")))
        assertTrue(traffic.isArrival(ac("AXM710")))
        // climbing away, on the ground, overflying high and level
        assertTrue(!traffic.isArrival(ac("CSZ328")))
        assertTrue(snap.aircraft.filter { it.altFt == null }.none { traffic.isArrival(it) })
        assertTrue(!traffic.isArrival(ac("GIA187")))
        assertTrue(traffic.isDeparture(ac("CSZ328")) || traffic.distNm(ac("CSZ328")) >= 8)
    }

    @Test fun aKnownRouteDecides() {
        val overflight = ac("MAS1447")
        assertTrue(traffic.isArrival(overflight, null))
        // either end of the route counts (the database stores some reversed)
        assertTrue(traffic.isArrival(overflight, setOf("WMKK", "WSSS")))
        // neither end is KUL: rejected unless low and close (MAS1447 is at 5350 ft, 17 NM)
        assertTrue(traffic.isArrival(overflight, setOf("WSSS", "WMKP")))
        assertTrue(!traffic.isArrival(ac("AXM710"), setOf("WSSS", "WMKP")))
        // the route never makes a climber an arrival
        assertTrue(!traffic.isArrival(ac("SIA338"), setOf("WMKK", "WSSS")))
        assertEquals(setOf("WSSS", "WMKK"), LiveParse.routeEndpoints("""{"response":{"flightroute":{"origin":{"icao_code":"WSSS"},"destination":{"icao_code":"WMKK"}}}}"""))
        assertNull(LiveParse.routeEndpoints("""{"response":"unknown callsign"}"""))
    }

    @Test fun parsesMetar() {
        val m = LiveParse.metar("""[{"wdir":"VRB","wspd":3,"altim":1007,"rawOb":"METAR WMKK 130600Z VRB03KT 9999 Q1007"}]""")!!
        assertNull(m.windFrom); assertEquals(3.0, m.windKt); assertEquals(1007, m.qnh)
        assertEquals(240.0, LiveParse.metar("""[{"wdir":240,"wspd":8,"altim":1009,"rawOb":"x"}]""")!!.windFrom)
    }

    private class Fake(var s: LiveSnapshot?, val m: Metar? = null) : LiveSource {
        override fun snapshot() = s
        override fun metar() = m
    }

    @Test fun spawnsRealArrivalsOnceAtTheirRealState() {
        val live = Scenario.byId("live")
        val src = Fake(snap, Metar(140.0, 12.0, 1009, "METAR WMKK 130600Z 14012KT"))
        val sim = Sim(air, Random(1), live, live = src).apply { pilotCalls = false }
        val ev = sim.tick(1.0)
        val spawned = sim.planes.toList()
        assertTrue(spawned.isNotEmpty())
        // only arrivals well inside the sector on the first snapshot
        for (p in spawned) {
            val a = snap.aircraft.first { it.callsign == p.callsign }
            assertTrue(traffic.isArrival(a)); assertEquals(a.altFt!!, p.alt, 1.0)
            assertTrue((traffic.pos(a) - p.pos).len() < 0.5)
        }
        assertEquals(spawned.size, ev.filterIsInstance<Event.Spawned>().size)
        assertEquals(1009, sim.qnh); assertEquals(140.0, sim.windFrom)
        assertNotNull(sim.metarNote)  // real wind favours 14
        // the same snapshot again: nobody twice
        sim.tick(1.0)
        assertEquals(spawned.size, sim.planes.size)
        // an arrival crossing the sector edge spawns
        val far = LiveAc("abc123", "MAS99", "A333", "9M-XXA", air.def.arp.lat + 1.70, air.def.arp.lon, 20000.0, 400.0, 180.0, -1500.0)
        src.s = LiveSnapshot(0, listOf(far)); sim.tick(1.0)
        assertTrue(sim.planes.none { it.callsign == "MAS99" })
        src.s = LiveSnapshot(0, listOf(far.copy(lat = air.def.arp.lat + 1.60))); sim.tick(1.0)
        assertTrue(sim.planes.any { it.callsign == "MAS99" && it.type.code == "A333" })
        assertEquals("ok", sim.liveStatus)
    }

    @Test fun fallsBackToGeneratedTrafficWhenTheFeedIsDown() {
        val sim = Sim(air, Random(1), Scenario.byId("live"), live = Fake(null)).apply { pilotCalls = false }
        repeat(400) { sim.tick(1.0) }
        assertTrue(sim.liveStatus!!.startsWith("feed down"))
        assertTrue(sim.planes.isNotEmpty())
    }
}
