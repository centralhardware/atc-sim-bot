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
}
