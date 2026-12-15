package atc

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.testcontainers.DockerClientFactory
import org.testcontainers.clickhouse.ClickHouseContainer
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The real thing in a container: Flyway applies V1 as a user with only the production grants (CREATE TABLE, INSERT,
 * SELECT on atc_sim.*), a second start applies nothing, and an upload reads back the same through every query.
 */
class ClickHouseHistoryTest {
    @Test fun migratesWithProductionGrantsAndRoundTrips() = runCase(preFlyway = false)

    @Test fun tablesFromBeforeFlywayAreBaselined() = runCase(preFlyway = true)

    private fun runCase(preFlyway: Boolean) {
        assumeTrue(runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false), "no docker")
        ClickHouseContainer("clickhouse/clickhouse-server:26.11").withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1").use { ch ->
            ch.start()
            val url = "http://${ch.host}:${ch.getMappedPort(8123)}"
            val http = HttpClient.newHttpClient()
            fun admin(q: String): String {
                val r = http.send(HttpRequest.newBuilder(URI("$url/?query=" + URLEncoder.encode(q, Charsets.UTF_8)))
                    .header("X-ClickHouse-User", ch.username).header("X-ClickHouse-Key", ch.password)
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
                check(r.statusCode() == 200) { r.body() }
                return r.body()
            }
            admin("CREATE DATABASE atc_sim")
            admin("CREATE USER atc_sim_rw IDENTIFIED BY 'pw'")
            admin("GRANT CREATE TABLE, INSERT, SELECT ON atc_sim.* TO atc_sim_rw")
            if (preFlyway) {
                // what builds before Flyway created: the same tables, seed still Nullable
                val v1 = resourceText("db/clickhouse/V1__init.sql")!!.lines().filterNot { it.trimStart().startsWith("--") }.joinToString("\n")
                for (st in v1.split(';').map { it.trim() }.filter { it.isNotEmpty() })
                    admin(st.replace("seed             Int64 DEFAULT 0,", "seed             Nullable(Int64),"))
            }

            val store = ClickHouseHistory(url, "atc_sim_rw", "pw")
            store.migrate()
            store.migrate() // nothing pending: a no-op
            assertEquals(if (preFlyway) "1\tBASELINE\t1\n2\tSQL\t1\n" else "1\tSQL\t1\n2\tSQL\t1\n",
                admin("SELECT version, type, toUInt8(success) FROM atc_sim.flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank"))
            if (!preFlyway) assertEquals("", admin("SELECT name FROM system.columns WHERE database = 'atc_sim' AND table != 'flyway_schema_history' AND type LIKE 'Nullable%'"))

            val sid = "browser-sid-1"
            val id = "6f1c7a52-2c43-4bb0-9b51-0a1f6d3e9c11"
            val meta = SessionMetaDto(id, "build", "training", "approach", timed = false, seed = null, rngSeed = 42, startedAt = 1_765_000_000_123,
                durationS = 4.0, score = 5, grade = "B", cmdLog = "[]")
            store.write(sid, UploadDto(meta,
                track = listOf(TrackRowDto(0.0, "MAS1", "A320", 1.5, -2.5, 9000, 270, 250, -500, 7000, 270, 250, "VECTORED", "H270", rwy = "32L")),
                events = listOf(EventRowDto(1.0, "score", cs = listOf("MAS1"), delta = 5, reason = "handoff", text = "handoff MAS1"))))
            store.write(sid, UploadDto(meta.copy(sessionId = "6f1c7a52-2c43-4bb0-9b51-0a1f6d3e9c12", seed = 777, startedAt = meta.startedAt - 1000)))

            val page = store.list(sid)
            assertEquals(listOf(id, "6f1c7a52-2c43-4bb0-9b51-0a1f6d3e9c12"), page.map { it.sessionId })
            assertNull(page[0].seed); assertEquals(777, page[1].seed)
            assertEquals(1, store.list(sid, beforeMs = meta.startedAt).size)
            assertEquals(sid, store.owner(id)); assertNull(store.owner("6f1c7a52-2c43-4bb0-9b51-0a1f6d3e9c99"))
            val d = store.detail(id)!!
            assertEquals(meta, d.meta)
            assertEquals("MAS1", d.track.single().cs); assertEquals("32L", d.track.single().rwy); assertEquals(-2.5, d.track.single().y)
            assertEquals(listOf("MAS1"), d.events.single().cs); assertEquals(5, d.events.single().delta)
            assertEquals(1, store.trackRows(id))
            assertTrue(store.list("someone-else").isEmpty())

            // V2: a login claims the browser's sessions; the anonymous list then no longer shows them
            assertEquals(0, store.userOf(id))
            store.claim(id, 42)
            store.claim(id, 77) // the first claim wins
            assertEquals(42, store.userOf(id))
            store.attach(sid, 42)
            assertEquals(42, store.userOf("6f1c7a52-2c43-4bb0-9b51-0a1f6d3e9c12"))
            assertEquals(2, store.listUser(42).size)
            assertTrue(store.listUser(77).isEmpty())
            assertTrue(store.list(sid).isEmpty())
        }
    }
}
