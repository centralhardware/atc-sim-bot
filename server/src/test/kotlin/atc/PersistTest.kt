package atc

import kotlinx.coroutines.*
import kotlin.random.Random
import kotlin.test.*

class PersistTest {
    private val air = Airspace.load()

    private fun fingerprint(s: Sim) = listOf(s.simTime, s.score, s.landed, s.spawned, s.atis) +
        s.planes.map { listOf(it.callsign, it.pos.x, it.pos.y, it.alt, it.hdg, it.phase) } +
        s.weather.map { listOf(it.centre.x, it.centre.y, it.intensity) }

    @Test fun aRestartRebuildsTheSessionFromItsLog() = runBlocking {
        val store = MemorySessionStore()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val a = Game(air, scope, tickMs = 5, rnd = { Random(11) }, store = store, sid = "s1", flushMs = 60_000)
            a.start("storm", timed = false)
            a.setSpeed(4)
            withTimeout(20_000) { while (a.sim!!.planes.none { !it.ai && !it.phase.terminal }) delay(5) }
            delay(200)
            val cs = a.sim!!.planes.first { !it.ai && !it.phase.terminal }.callsign
            a.command(cs, "H270 A50")
            a.setSpeed(2)
            delay(300)
            a.command(null, "$cs S210")
            delay(200)
            a.setPaused(true)
            a.flush()
            delay(300)   // the store write runs off the tick
            val before = fingerprint(a.sim!!)
            assertTrue(a.sim!!.simTime > 30)

            // "restart": a new game for the same browser, with nothing in memory
            val b = Game(air, scope, tickMs = 5, store = store, sid = "s1", flushMs = 60_000)
            b.restoreIfSaved()
            assertEquals(before, fingerprint(b.sim!!))
            // every plane's full state, FSM regions and clearances included, and the next ticks behave the same
            fun deep(s: Sim) = s.planes.map { p -> listOf(p.callsign, p.pos, p.alt, p.hdg, p.ias, p.vs, p.cmdHdg, p.cmdAlt, p.cmdIas,
                p.phase, p.fsm.vertical, p.fsm.speedAssigned, p.fsm.owner, p.fsm.ground, p.fsm.leg, p.fsm.rwy?.id, p.fsm.fix?.name,
                p.fsm.requestState, p.fsm.contacted, p.altAssigned, p.viaStar, p.expediteFpm, p.approachName) }
            assertEquals(deep(a.sim!!), deep(b.sim!!))
            repeat(20) { a.stepNow(); b.stepNow() }
            assertEquals(deep(a.sim!!), deep(b.sim!!))
            assertEquals(fingerprint(a.sim!!), fingerprint(b.sim!!))
            assertTrue(b.paused)
            assertTrue(b.hello().any { "Session restored after a server restart" in it })

            // stopping ends the saved run: nothing left to restore
            b.stop(); delay(300)
            assertNull(store.load("s1"))
            val c = Game(air, scope, store = store, sid = "s1")
            c.restoreIfSaved()
            assertNull(c.sim)
        } finally { scope.cancel() }
    }

    @Test fun liveSessionsAreNotSaved() = runBlocking {
        val store = MemorySessionStore()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val g = Game(air, scope, tickMs = 5, store = store, sid = "s2", liveSource = object : LiveSource { override fun snapshot() = null })
            g.start("live")
            delay(100); g.flush(); delay(100)
            assertNull(store.load("s2"))
        } finally { scope.cancel() }
    }

    @Test fun aSessionFromAnotherBuildIsNotReplayed() = runBlocking {
        val store = MemorySessionStore()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val a = Game(air, scope, tickMs = 5, rnd = { Random(2) }, store = store, sid = "s3", flushMs = 60_000, buildId = "old")
            a.start("quiet", timed = false)
            delay(200); a.setPaused(true); a.flush(); delay(200)
            assertNotNull(store.load("s3"))
            val b = Game(air, scope, tickMs = 5, store = store, sid = "s3", buildId = "new")
            b.restoreIfSaved()
            assertNull(b.sim, "not replayed on other code")
            assertTrue(b.hello().any { "server was updated" in it })
            delay(200)
            assertNull(store.load("s3"), "the stale run is closed")
        } finally { scope.cancel() }
    }
}
