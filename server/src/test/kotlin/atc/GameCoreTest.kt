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

    /** Every score change is an event (Sim.score has a private setter: only award() changes it); they add up. */
    @Test fun everyScoreChangeIsAnEventAndTheyAddUp() {
        for ((sc, seed) in listOf("peak" to 3, "storm" to 4, "endless" to 5)) {
            val out = mutableListOf<ServerMsg>()
            val g = GameCore(air, out = { out += it })
            g.start(g.newSpec(sc, Position.APPROACH, null, timed = false, Random(seed)))
            // nobody works the traffic: planes leave the sector, lose separation, collide
            repeat(2400) { if (g.running) g.step(1.0) }
            val s = g.sim!!
            assertTrue(s.scoreEvents.isNotEmpty(), sc)
            assertEquals(s.score, s.scoreEvents.sumOf { it.delta }, sc)
            for (e in s.scoreEvents) {
                assertTrue(e.delta != 0 && e.text.isNotBlank() && e.cs.isNotEmpty(), "$sc $e")
                assertTrue(e.cs.all { it in e.text }, "$sc: the text names the planes: $e")
            }
            // the UI got each one exactly once, in order
            assertEquals(s.scoreEvents, out.filterIsInstance<ScoreMsg>().flatMap { it.events }, sc)
            if (g.running) g.stop()
            assertEquals(s.scoreEvents, out.filterIsInstance<SummaryMsg>().single().events, sc)
        }
    }

    @Test fun scoreEventsCarryTheDetails() {
        val g = GameCore(air, out = {}) { readbackErrorRate = 0.0; pilotCalls = false; windDrifts = false }
        g.start(g.newSpec("quiet", Position.APPROACH, null, timed = false, Random(1)))
        var guard = 0
        while (g.sim!!.active().count { !it.ai && !it.departure } < 2 && guard++ < 3000) g.step(1.0)
        val (a, b) = g.sim!!.active().filter { !it.ai && !it.departure }.take(2)
        // put them on top of each other: a separation loss with its distance and height difference
        b.pos = a.pos + Vec(1.0, 0.0); b.alt = a.alt + 400
        g.step(1.0)
        val e = g.sim!!.scoreEvents.last { it.reason == "sep_loss" }
        assertEquals(-5, e.delta)
        assertEquals(setOf(a.callsign, b.callsign), e.cs.toSet())
        assertTrue(Regex("""separation loss \S+/\S+, \d+\.\d NM / \d+ ft""").matches(e.text), e.text)
    }
}
