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
}
