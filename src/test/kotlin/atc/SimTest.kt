package atc

import kotlin.random.Random
import kotlin.test.*

class SimTest {
    private val air = Airspace.load()

    @Test fun parsesMultipleCommands() {
        assertEquals(
            listOf(Cmd.Heading(270, null), Cmd.Altitude(5000), Cmd.Speed(210)),
            parseCommands("h270 A50 S210"),
        )
        assertEquals(listOf(Cmd.Heading(90, 'L'), Cmd.Altitude(12000)), parseCommands("L090 FL120"))
        assertEquals(listOf(Cmd.Direct("VKL"), Cmd.Ils("32L")), parseCommands("DCT VKL ILS 32L"))
        assertEquals(listOf(Cmd.GoAround), parseCommands("GA"))
        assertNull(parseCommands("hello"))
        assertNull(parseCommands("H400"))
    }

    @Test fun runwaysPointNorthWest() {
        val r = air.runway("32L")!!
        assertTrue(r.course in 320.0..335.0, "course ${r.course}")
    }

    @Test fun planeOnFinalLands() {
        val sim = Sim(air, Random(1))
        sim.nextSpawn = 1e9
        val r = air.runway("32R")!!
        val start = r.thr + unit(r.course + 180).let { Vec(it.x * 12, it.y * 12) }
        val p = Plane("MAS1", "Malaysian", air.types.getValue("A330"), start, 3000.0, r.course, 180.0)
        sim.planes += p
        assertTrue(sim.apply(p, parseCommands("ILS 32R")!!).startsWith("Cleared ILS 32R"))
        var events = emptyList<Event>()
        repeat(400) { if (p.status == Status.AIRBORNE) events = events + sim.tick(3.0) }
        assertEquals(Status.LANDED, p.status, sim.renderScope(1))
        assertTrue(events.any { it is Event.Landed })
    }

    @Test fun headingTurnsLeftWhenTold() {
        val sim = Sim(air, Random(1)); sim.nextSpawn = 1e9
        val p = Plane("AXM1", "Red Cap", air.types.getValue("A320"), Vec(0.0, -20.0), 8000.0, 0.0, 250.0)
        sim.planes += p
        sim.apply(p, parseCommands("L090")!!)
        sim.tick(3.0)
        assertEquals(351.0, p.hdg, 0.01)
    }

    @Test fun separationLossPenalised() {
        val sim = Sim(air, Random(1)); sim.nextSpawn = 1e9
        sim.planes += Plane("A1", "x", air.types.getValue("A320"), Vec(0.0, 10.0), 8000.0, 90.0, 250.0)
        sim.planes += Plane("A2", "x", air.types.getValue("A320"), Vec(1.0, 10.0), 8500.0, 90.0, 250.0)
        val ev = sim.tick(3.0)
        assertTrue(ev.any { it is Event.SepLoss })
        assertEquals(-5, sim.score)
        sim.tick(3.0)
        assertEquals(-5, sim.score) // penalised once per conflict
    }
}
