package atc

import atc.protocol.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.ktor.websocket.*
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.test.*

class WsProtocolTest {
    private val air = Airspace.load()

    private var now = 0L
    private lateinit var sessions: Sessions

    private fun ApplicationTestBuilder.setup(max: Int = 20) = application {
        sessions = Sessions(this, air, max = max, clock = { now }) { scope, _ ->
            Game(air, scope, tickMs = 30, rnd = { Random(7) }) { readbackErrorRate = 0.0; pilotCalls = false; windDrifts = false }
        }
        module(sessions)
    }

    private suspend fun DefaultClientWebSocketSession.next(): ServerMsg {
        val f = incoming.receive() as Frame.Text
        return ProtocolJson.decodeFromString(ServerMsg.serializer(), f.readText())
    }

    private suspend fun DefaultClientWebSocketSession.sendMsg(m: ClientMsg) =
        send(Frame.Text(ProtocolJson.encodeToString(ClientMsg.serializer(), m)))

    private suspend inline fun <reified T : ServerMsg> DefaultClientWebSocketSession.await(crossinline pred: (T) -> Boolean = { true }): T =
        withTimeout(10_000) { while (true) { val m = next(); if (m is T && pred(m)) return@withTimeout m }; error("unreachable") }

    @Test fun sessionsAreIsolatedCappedAndReaped() = testApplication {
        setup(max = 2)
        val c = createClient { install(WebSockets) }
        assertEquals(HttpStatusCode.OK, c.get("/health").status)
        assertEquals(HttpStatusCode.OK, c.get("/favicon.ico").status)
        val index = c.get("/index.html")
        assertEquals(HttpStatusCode.OK, index.status)
        assertTrue(index.headers[HttpHeaders.CacheControl].orEmpty().contains("no-cache"))
        c.webSocket("/ws?sid=aaaaaaaa1") {
            await<StaticMsg>()
            sendMsg(ControlMsg("start"))
            await<StateMsg> { it.running }
        }
        c.webSocket("/ws?sid=bbbbbbbb2") {
            await<StaticMsg>()
            assertFalse(await<StateMsg>().running) // its own sim, not the first browser's
        }
        c.webSocket("/ws?sid=cccccccc3") {
            val reason = closeReason.await()
            assertEquals(CloseReason.Codes.TRY_AGAIN_LATER.code, reason?.code)
        }
        c.webSocket("/ws?sid=aaaaaaaa1") {
            await<StaticMsg>()
            assertTrue(await<StateMsg>().running) // reconnect finds the same sim
        }
        assertEquals(2, sessions.count())
    }

    @Test fun idleSessionsAreReaped() = kotlinx.coroutines.test.runTest {
        var t = 0L
        val s = Sessions(this, air, max = 5, clock = { t }) { scope, _ -> Game(air, scope) }
        s.attach("aaaaaaaa1"); s.attach("bbbbbbbb2")
        s.detach("aaaaaaaa1") // b stays connected
        t += s.idleMs + 1
        assertEquals(1, s.reap())
        assertEquals(1, s.count())
        assertNotNull(s.attach("cccccccc3"))
        s.detach("bbbbbbbb2"); s.detach("cccccccc3")
        t += s.idleMs + 1
        assertEquals(2, s.reap())
        assertEquals(0, s.count())
    }

    @Test fun protocolRoundTrip() = testApplication {
        setup()
        val c = createClient { install(WebSockets) }
        c.webSocket("/ws?sid=roundtrip1") {
            // hello: geometry, then state
            val st = await<StaticMsg>()
            assertTrue(st.runways.any { it.id == "32L" && it.active })
            assertTrue(st.stars.isNotEmpty())
            assertFalse(await<StateMsg>().running)

            sendMsg(ControlMsg("start"))
            // the first arrival checks in, then shows up in the next state
            val call = await<RadioMsg> { it.cs != null && it.text.startsWith("Kuala Lumpur Approach") }
            val plane = await<StateMsg> { s -> s.running && s.planes.any { it.cs == call.cs } }.planes.first { it.cs == call.cs }
            assertEquals("ON_STAR", plane.phase)

            // command with an explicit callsign: controller line, then the pilot readback in ICAO phraseology
            sendMsg(CommandMsg("H270 A50", callsign = plane.cs))
            assertEquals("atc", await<RadioMsg> { it.cs == plane.cs && it.from == "atc" }.from)
            val readback = await<RadioMsg> { it.cs == plane.cs && it.from == "pilot" }
            assertTrue(readback.text.contains("heading two seven zero", ignoreCase = true), readback.text)
            assertTrue(await<StateMsg> { s -> s.planes.any { it.cs == plane.cs && it.phase == "VECTORED" } }.running)

            // callsign spoken in the text, full phrase
            sendMsg(CommandMsg("${plane.spoken}, reduce speed two one zero knots"))
            assertTrue(await<RadioMsg> { it.cs == plane.cs && it.from == "pilot" }.text.contains("two one zero knots"))

            // garbage → say again; unknown callsign → error
            sendMsg(CommandMsg("blah", callsign = plane.cs))
            assertTrue(await<RadioMsg> { it.from == "pilot" }.text.startsWith("Say again"))
            sendMsg(CommandMsg("XXX999 H090"))
            assertTrue(await<ErrorMsg>().text.contains("unknown callsign"))

            sendMsg(ControlMsg("speed", 4))
            await<StateMsg> { it.speed == 4 }
            // pause: the clock freezes, commands still get read back; resume: time moves again
            sendMsg(PauseMsg)
            val frozen = await<StateMsg> { it.paused }
            kotlinx.coroutines.delay(300)
            sendMsg(CommandMsg("A60", callsign = plane.cs))
            assertTrue(await<RadioMsg> { it.cs == plane.cs && it.from == "pilot" && it.text.contains("six thousand") }.text.isNotEmpty())
            assertEquals(frozen.time, await<StateMsg>().time)
            sendMsg(ResumeMsg)
            assertTrue(await<StateMsg> { !it.paused && it.time > frozen.time }.running)

            sendMsg(ControlMsg("stop"))
            await<StateMsg> { !it.running }
        }
    }
}
