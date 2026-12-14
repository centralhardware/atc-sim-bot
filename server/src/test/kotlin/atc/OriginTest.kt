package atc

import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.*

class OriginTest {
    private val air = Airspace.load()

    @Test fun everyOriginHasAStarFacingIt() {
        assertTrue(air.def.airports.size >= 30)
        for (a in air.def.airports) {
            val b = air.bearingTo(a.icao)!!
            val star = air.starsToward(b).first()
            assertTrue(abs(angleDiff(b, star.entry.pos.bearing())) <= ORIGIN_STAR_MAX_DEG, "${a.iata} at %.0f° → ${star.name}".format(b))
        }
        // the cases from the bug report
        fun starFor(icao: String) = air.starsToward(air.bearingTo(icao)!!).first().entry.name
        assertTrue(starFor("WSSS") in setOf("GUPTA", "PULIP", "SAROX"), starFor("WSSS"))
        assertTrue(starFor("WSSS") == "GUPTA")
        for (nw in listOf("WMKP", "VTBS")) assertTrue(starFor(nw) in setOf("KAKAK", "NIREN", "PUGER", "PULIP"), "$nw: ${starFor(nw)}")
        for (e in listOf("WBKK", "WBGG")) assertEquals("SAROX", starFor(e), e)
        // every airline route is in the airport table
        for (al in air.def.airlines) for (o in al.routes.keys) assertNotNull(air.airport(o), "${al.icao} → $o")
    }

    @Test fun generatedArrivalsComeFromTheirOriginsSide() {
        val sim = Sim(air, Random(9)).apply { pilotCalls = false; weatherEnabled = false }
        var n = 0
        repeat(400) {
            sim.spawn()?.let { p ->
                n++
                assertTrue(p.origin.isNotEmpty(), p.callsign)
                val icao = p.callsign.takeWhile { it.isLetter() }
                assertTrue(p.origin in air.def.airlines.first { it.icao == icao }.routes, "${p.callsign} from ${p.origin}")
                val b = air.bearingTo(p.origin)!!
                assertTrue(abs(angleDiff(b, p.fsm.star.entry.pos.bearing())) <= ORIGIN_STAR_MAX_DEG, "${p.callsign} ${p.origin} on ${p.fsm.star.name}")
                p.fsm.process(Sensed(Facts(outOfSector = true)))   // out of the way: keep spawning
            }
        }
        assertTrue(n > 100, "spawned $n")
    }

    @Test fun generatedDeparturesHeadForTheirDestination() {
        val sim = Sim(air, Random(4)).apply { pilotCalls = false; weatherEnabled = false }
        repeat(60) {
            val p = sim.spawnDeparture() ?: return@repeat
            assertTrue(p.dest.isNotEmpty())
            assertEquals(air.bearingTo(p.dest)!!, p.exitBearing, 1e-9)
            p.fsm.process(Sensed(Facts(outOfSector = true)))
        }
    }
}
