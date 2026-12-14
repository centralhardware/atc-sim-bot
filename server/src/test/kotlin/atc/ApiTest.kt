package atc

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.Json
import kotlin.test.*

/** The HTTP API the browser's sim uses: data files, the NLU fallback, the live feed, pilot voices. */
class ApiTest {
    private val air = Airspace.load()
    private val json = Json { ignoreUnknownKeys = true }

    private val fakeLive = object : LiveSource {
        override fun snapshot() = LiveSnapshot(1000, listOf(LiveAc("abc123", "MAS123", "A333", null, 3.0, 101.7, 9000.0, 250.0, 330.0, -800.0)))
        override fun metar() = Metar.fromRaw(320.0, 8.0, 1009, "WMKK 141900Z 32008KT 9999 FEW020 27/24 Q1009 NOSIG")
        override fun routeEndpoints(callsign: String) = if (callsign == "MAS123") setOf("WSSS", "WMKK") else null
        override fun routeOrigin(callsign: String) = if (callsign == "MAS123") "WSSS" else null
    }

    private fun ApplicationTestBuilder.setup() = application {
        module(air, live = { fakeLive }, speech = { null })
    }

    @Test fun dataFilesAreServedAndNothingElse() = testApplication {
        setup()
        val a = client.get("/data/airspace.json")
        assertEquals(HttpStatusCode.OK, a.status)
        assertEquals(resourceText("airspace.json"), a.bodyAsText())
        assertEquals(HttpStatusCode.OK, client.get("/data/scenarios/index.json").status)
        assertEquals(HttpStatusCode.OK, client.get("/data/wmkk_ground.json").status)
        for (bad in listOf("/data/nlu/model.onnx", "/data/../application.conf", "/data/scenarios/../airspace.json", "/data/x.json"))
            assertEquals(HttpStatusCode.NotFound, client.get(bad).status, bad)
    }

    @Test fun nluAnswersWithCommandsOrNull() = testApplication {
        setup()
        val r = json.decodeFromString(NluReply.serializer(), client.post("/nlu") { setBody("descend to three thousand feet please") }.bodyAsText())
        assertEquals(listOf<Cmd>(Cmd.Altitude(3000)), r.cmds)
        // the reply round-trips any command list
        val all = listOf(Cmd.Heading(270, 'L'), Cmd.Altitude(3000), Cmd.Ils("32R", "MOTKA"), Cmd.GoAround, Cmd.Report(ReportKind.LEVEL), Cmd.Ack(AckKind.ROGER))
        assertEquals(all, json.decodeFromString(NluReply.serializer(), json.encodeToString(NluReply.serializer(), NluReply(all))).cmds)
    }

    @Test fun liveFeedWithRoutes() = testApplication {
        setup()
        val d = json.decodeFromString(LiveDto.serializer(), client.get("/live?cs=MAS123,AXM9").bodyAsText())
        assertEquals("MAS123", d.snapshot!!.aircraft.single().callsign)
        assertEquals(1009, d.metar!!.qnh)
        assertEquals(setOf("WSSS", "WMKK"), d.endpoints["MAS123"]!!.toSet())
        assertEquals("WSSS", d.origins["MAS123"])
        assertFalse("AXM9" in d.endpoints)
    }

    @Test fun sayServesTheLineInTheVoiceOnceSynthesised() = testApplication {
        val fake = TtsTest.Fake()
        application { module(air, live = { fakeLive }, speech = { fake }) }
        val a = client.get("/say?v=3&t=" + "Malaysian 123, heading two seven zero".encodeURLParameter())
        assertEquals(HttpStatusCode.OK, a.status)
        assertEquals("3:Malaysian 123, heading two seven zero", a.bodyAsText())
        assertEquals("audio/wav", a.contentType()?.withoutParameters()?.toString())
        client.get("/say?v=3&t=" + "Malaysian 123, heading two seven zero".encodeURLParameter())
        assertEquals(1, fake.calls, "the second request is served from the cache")
    }

    @Test fun sayWithoutVoicesIsUnavailable() = testApplication {
        setup()
        assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/say?v=3&t=hello").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/say?v=3").status)
    }
}
