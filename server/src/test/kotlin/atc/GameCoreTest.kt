package atc

import atc.protocol.*
import kotlin.random.Random
import kotlin.test.*

/** The host-independent session (what the browser runs): a logged session replays to the same state. */
class GameCoreTest {
    private val air = Airspace.load()

    private fun deep(s: Sim) = s.planes.map { p -> listOf(p.callsign, p.pos, p.alt, p.hdg, p.ias, p.vs, p.cmdHdg, p.cmdAlt, p.cmdIas,
        p.phase, p.fsm.vertical, p.fsm.speedAssigned, p.fsm.owner, p.fsm.ground, p.fsm.leg, p.fsm.rwy?.id, p.fsm.fix?.name,
        p.fsm.requestState, p.fsm.contacted, p.altAssigned, p.viaStar, p.expediteFpm, p.approachName) } + listOf(s.simTime, s.score, s.landed)

    @Test fun aLoggedSessionReplaysExactlyAndKeepsGoingTheSame() {
        val msgs = mutableListOf<ServerMsg>()
        val log = mutableListOf<LogEntry>()
        val a = GameCore(air, out = { msgs += it })
        a.record = { log += it }
        val spec = a.newSpec("peak", Position.APPROACH, null, timed = false, Random(5))
        a.start(spec)
        repeat(300) { i ->
            a.step(1.0)
            if (i % 40 == 20) a.sim!!.active().firstOrNull { !it.ai && !it.departure }?.let { p ->
                a.command(p.callsign, "H${(i % 3 + 1) * 90} A${40 + i % 4 * 10}")
                // a line only the server's model reads: its answer is logged and used on replay
                a.command(p.callsign, "some words the parsers miss", nlu = listOf(Cmd.Speed(210)))
            }
        }
        assertTrue(log.any { it is LogEntry.Command && it.nlu != null })
        assertTrue(msgs.any { it is RadioMsg && it.from == "pilot" })

        val out = mutableListOf<ServerMsg>()
        val b = GameCore(air, out = { out += it })
        b.replaying = true
        b.start(spec)
        b.replay(log)
        assertTrue(out.isEmpty(), "nothing goes out while replaying")
        assertEquals(deep(a.sim!!), deep(b.sim!!))
        assertEquals(a.radio.map { it.text }, b.radio.map { it.text })
        repeat(30) { a.step(2.0); b.step(2.0) }
        assertEquals(deep(a.sim!!), deep(b.sim!!))
    }

    /** How long a browser reload of a 2-hour session takes to rebuild (JVM time; wasm is slower, see the report). */
    @Test fun replayTimeOfALongSession() {
        val log = mutableListOf<LogEntry>()
        val a = GameCore(air, out = {})
        a.record = { e -> val l = log.lastOrNull(); if (e is LogEntry.Ticks && l is LogEntry.Ticks && l.dt == e.dt) log[log.lastIndex] = l.copy(n = l.n + e.n) else log += e }
        val spec = a.newSpec("endless", Position.APPROACH, null, timed = false, Random(8))
        a.start(spec)
        repeat(7200) { a.step(1.0) }
        val b = GameCore(air, out = {})
        b.replaying = true
        b.start(spec)
        val t0 = System.nanoTime()
        b.replay(log)
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("REPLAY 2h endless: ${log.size} log entries, ${b.sim!!.planes.size} planes ever, $ms ms on the JVM")
        assertEquals(deep(a.sim!!), deep(b.sim!!))
    }

    @Test fun protocolRoundTrip() {
        val out = mutableListOf<ServerMsg>()
        val g = GameCore(air, out = { out += it }) { readbackErrorRate = 0.0; pilotCalls = false; windDrifts = false }
        val st = g.staticMsg()
        assertTrue(st.runways.any { it.id == "32L" && it.active })
        assertTrue(st.stars.isNotEmpty())
        assertFalse(g.stateMsg().running)
        g.start(g.newSpec(null, Position.APPROACH, null, timed = true, Random(7)))
        fun <T> last(f: (ServerMsg) -> T?) = out.asReversed().firstNotNullOf(f)
        var guard = 0
        while (out.none { it is RadioMsg && it.cs != null && it.text.startsWith("Kuala Lumpur Approach") } && guard++ < 2000) g.step(1.0)
        val call = last { (it as? RadioMsg)?.takeIf { m -> m.cs != null && m.text.startsWith("Kuala Lumpur Approach") } }
        val plane = g.stateMsg().planes.first { it.cs == call.cs }
        assertEquals("ON_STAR", plane.phase)

        // command with an explicit callsign: controller line, then the pilot readback in ICAO phraseology
        out.clear()
        g.command(plane.cs, "H270 A50")
        assertEquals(listOf("atc", "pilot"), out.filterIsInstance<RadioMsg>().map { it.from })
        assertTrue(out.filterIsInstance<RadioMsg>().last().text.contains("heading two seven zero", ignoreCase = true))
        assertEquals("VECTORED", g.stateMsg().planes.first { it.cs == plane.cs }.phase)

        // callsign spoken in the text, full phrase
        out.clear(); g.command(null, "${plane.spoken}, reduce speed two one zero knots")
        assertTrue(out.filterIsInstance<RadioMsg>().last().text.contains("two one zero knots"))
        // garbage → say again; unknown callsign → error
        out.clear(); g.command(plane.cs, "blah")
        assertTrue(out.filterIsInstance<RadioMsg>().last().text.startsWith("Say again"))
        out.clear(); g.command(null, "XXX999 H090")
        assertTrue(out.filterIsInstance<ErrorMsg>().single().text.contains("unknown callsign"))

        g.setSpeed(4); assertEquals(4, g.stateMsg().speed)
        g.setPaused(true)
        assertTrue(g.stateMsg().paused)
        out.clear(); g.command(plane.cs, "A60")
        assertTrue(out.filterIsInstance<RadioMsg>().any { it.from == "pilot" && it.text.contains("six thousand") })
        g.setPaused(false)
        g.stop()
        assertFalse(g.stateMsg().running)
        assertTrue(out.any { it is SummaryMsg })
    }
}
