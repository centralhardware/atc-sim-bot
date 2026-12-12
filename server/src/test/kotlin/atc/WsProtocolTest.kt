package atc

import atc.protocol.*
import io.ktor.client.plugins.cookies.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.forms.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.ktor.websocket.*
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.test.*

class WsProtocolTest {
    private val air = Airspace.load()

    private fun ApplicationTestBuilder.setup() = application {
        val game = Game(air, this, tickMs = 30, rnd = { Random(7) }) {
            readbackErrorRate = 0.0; pilotCalls = false; windDrifts = false
        }
        module(game, "secret")
    }

    private suspend fun DefaultClientWebSocketSession.next(): ServerMsg {
        val f = incoming.receive() as Frame.Text
        return ProtocolJson.decodeFromString(ServerMsg.serializer(), f.readText())
    }

    private suspend fun DefaultClientWebSocketSession.sendMsg(m: ClientMsg) =
        send(Frame.Text(ProtocolJson.encodeToString(ClientMsg.serializer(), m)))

    private suspend inline fun <reified T : ServerMsg> DefaultClientWebSocketSession.await(pred: (T) -> Boolean = { true }): T =
        withTimeout(10_000) { while (true) { val m = next(); if (m is T && pred(m)) return@withTimeout m }; error("unreachable") }

    @Test fun loginIsRequired() = testApplication {
        setup()
        val c = createClient { followRedirects = false }
        assertEquals(HttpStatusCode.Found, c.get("/").status)
        assertEquals(HttpStatusCode.OK, c.get("/health").status)
        assertEquals(HttpStatusCode.Unauthorized, c.submitForm("/login", parameters { append("password", "nope") }).status)
    }

    @Test fun protocolRoundTrip() = testApplication {
        setup()
        val c = createClient {
            install(HttpCookies)
            install(WebSockets)
            followRedirects = false
        }
        assertEquals(HttpStatusCode.Found, c.submitForm("/login", parameters { append("password", "secret") }).status)
        c.webSocket("/ws") {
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
            assertTrue(readback.text.contains("heading two seven zero"), readback.text)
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
            sendMsg(ControlMsg("stop"))
            await<StateMsg> { !it.running }
        }
    }
}
