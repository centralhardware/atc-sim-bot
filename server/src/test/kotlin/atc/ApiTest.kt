package atc

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.Json
import kotlin.test.assertTrue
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
        for (f in DATA_FILES) assertEquals(HttpStatusCode.OK, client.get("/data/$f").status, f)
        val bad = listOf(
            "/data/nlu/model.onnx", "/data/x.json", "/data/application.conf", "/data/logback.xml", "/data/scenarios/", "/data/",
            "/data/../application.conf", "/data/scenarios/../airspace.json", "/data//airspace.json",
            "/data/%2e%2e/application.conf", "/data/scenarios/%2e%2e/airspace.json", "/data/%2E%2E%2Fapplication.conf",
            "/data/..%2fapplication.conf", "/data/%252e%252e/application.conf",
            "/data/airspace.json%00", "/data/AIRSPACE.JSON",
        )
        // every scenario the client can pick is listed
        val ids = json.decodeFromString<List<String>>(resourceText("scenarios/index.json")!!)
        for (id in ids) assertTrue("scenarios/$id.json" in DATA_FILES, id)
        for (b in bad) assertEquals(HttpStatusCode.NotFound, client.get(b).status, b)
    }

    @Test fun nluIsServedToTheBrowserAndNotRunHere() = testApplication {
        setup()
        val w = client.get("/data/nlu/weights.json")
        assertEquals(HttpStatusCode.OK, w.status)
        assertEquals(HttpStatusCode.NotModified, client.get("/data/nlu/weights.json") { header(HttpHeaders.IfNoneMatch, w.headers[HttpHeaders.ETag]!!) }.status)
        assertEquals(HttpStatusCode.OK, client.get("/data/nlu/vocab.json").status)
        assertEquals(HttpStatusCode.NotFound, client.post("/nlu") { setBody("descend 3000") }.status)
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
