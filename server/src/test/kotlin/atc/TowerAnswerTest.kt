package atc

import atc.protocol.*
import kotlin.random.Random
import kotlin.test.*

/** The answer to tower's release request, the way the player gives it: buttons, short form and phrases, through [GameCore]. */
class TowerAnswerTest {
    private val out = mutableListOf<ServerMsg>()

    /** A session in which tower is asking for a release, and the departure it asks about. */
    private fun asked(icao: String): Triple<GameCore, Plane, Plane> {
        out.clear()
        val g = GameCore(Airspace.load(icao), out = { out += it }, parse = { parseLine(it) })
        val s = g.start(g.newSpec("quiet", Position.APPROACH, 5, timed = false, Random(2)))
        g.command(null, "TWR STOP")
        var dep: Plane? = null; var t = 0
        while (dep == null && t++ < 6000) { g.step(1.0); dep = s.planes.firstOrNull { it.release == ReleaseState.REQUESTED } }
        val flying = assertNotNull(s.active().firstOrNull { !it.ai }, "an arrival to have selected")
        out.clear()
        return Triple(g, assertNotNull(dep, "$icao: tower asks for a release"), flying)
    }

    @Test fun everyWayOfAnswering() {
        for (a in Airspace.airports) {
            val (g, dep, flying) = asked(a.icao)
            val cs = dep.callsign; val spoken = Phrase.callsign(dep)
            fun say(callsign: String?, text: String, want: ReleaseState) {
                dep.release = ReleaseState.REQUESTED; out.clear()
                g.command(callsign, text)
                assertEquals(want, dep.release, "${a.icao}: '$text' with $callsign selected: $out")
            }
            say(cs, "REL", ReleaseState.RELEASED) // the button
            say(cs, "NREL", ReleaseState.HELD)
            say(null, "$cs REL", ReleaseState.RELEASED)
            say(null, "${cs.lowercase()} release", ReleaseState.RELEASED)
            say(null, "$cs not released", ReleaseState.HELD)
            say(null, "$spoken released", ReleaseState.RELEASED)
            say(null, "$spoken hold for release", ReleaseState.HELD)
            say(null, "released", ReleaseState.RELEASED) // the only one asked about
            say(flying.callsign, "release", ReleaseState.RELEASED)
            say(flying.callsign, "${cs.lowercase()} release", ReleaseState.RELEASED)
            // anything else to it explains what tower takes
            say(cs, "H270", ReleaseState.REQUESTED)
        }
    }

    @Test fun aReleasedDepartureTakesOff() {
        val (g, dep, _) = asked("WSSS")
        g.command(dep.callsign, "REL")
        var t = 0
        while (dep.taxiOut != null && t++ < 1200) g.step(1.0)
        assertNull(dep.taxiOut, "airborne after REL")
    }
}
