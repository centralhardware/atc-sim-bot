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
            // for V3, and nothing more
            admin("GRANT ALTER ADD COLUMN ON atc_sim.sessions TO atc_sim_rw")
            admin("GRANT DROP TABLE ON atc_sim.session_owner TO atc_sim_rw")
            // for V4
            admin("GRANT DROP TABLE ON atc_sim.track TO atc_sim_rw")
            admin("GRANT DROP TABLE ON atc_sim.events TO atc_sim_rw")
            // for V5
            admin("GRANT ALTER DROP COLUMN ON atc_sim.sessions TO atc_sim_rw")
            // for V6
            admin("GRANT DROP TABLE ON atc_sim.track_points TO atc_sim_rw")
            if (preFlyway) {
                // what builds before Flyway created: the same tables, seed still Nullable
                val v1 = resourceText("db/clickhouse/V1__init.sql")!!.lines().filterNot { it.trimStart().startsWith("--") }.joinToString("\n")
                for (st in v1.split(';').map { it.trim() }.filter { it.isNotEmpty() })
                    admin(st.replace("seed             Int64 DEFAULT 0,", "seed             Nullable(Int64),"))
            }

            val store = ClickHouseHistory(url, "atc_sim_rw", "pw")
            // up to V2, with a claimed and an unclaimed session in it: V3 moves the claim onto the row
            store.migrate(target = "2")
            val c1 = "6f1c7a52-2c43-4bb0-9b51-0a1f6d3e9c21"; val c2 = "6f1c7a52-2c43-4bb0-9b51-0a1f6d3e9c22"
            val oldLog = """{"spec":{"scenario":"quiet"},"log":[{"type":"t","dt":1.0,"n":6},{"type":"c","callsign":"AXM1","text":"descend via star"},{"type":"t","dt":4.0,"n":3}]}"""
            for (c in listOf(c1, c2)) admin("INSERT INTO atc_sim.sessions (sid, session_id, build, scenario, position, started_at, updated_at, cmd_log) " +
                "VALUES ('old-sid', '$c', 'b', 'quiet', 'approach', now64(3), now64(3), '${if (c == c1) oldLog else ""}')")
            admin("INSERT INTO atc_sim.track (session_id, t, callsign, x, y, alt, hdg, gs, vs, recorded_at) VALUES ('$c1', 12.5, 'AXM1', 1, 2, 5000, 90, 250, 0, now())")
            admin("INSERT INTO atc_sim.events (session_id, t, kind, text, callsigns, recorded_at) VALUES ('$c1', 13, 'radio', 'hello', ['AXM1'], now())")
            admin("INSERT INTO atc_sim.session_owner VALUES ('$c1', 55, now64(3) - 10), ('$c1', 66, now64(3))")
            store.migrate()
            store.migrate() // nothing pending: a no-op
            // the airports came in once, and read back as they are in the files
            assertEquals("${Airspace.airports.size}\n", admin("SELECT count() FROM atc_sim.airports"))
            val stored = store.airports().associateBy { it.icao }; val bundled = AirportData.fromMigrations()
            assertEquals(bundled.map { it.icao }.toSet(), stored.keys)
            assertEquals(ScenarioRows.fromMigrations(), store.scenarios())
            for (a in bundled) assertTrue(a == stored[a.icao], "${a.icao} differs from its migration") // not assertEquals: the data is too long for the CI log
            assertEquals(55, store.userOf(c1), "the first claim")
            assertEquals(0, store.userOf(c2))
            assertEquals(listOf(c1), store.listUser(55).map { it.sessionId })
            assertEquals(listOf(c2), store.list("old-sid").map { it.sessionId })
            assertEquals("0\n", admin("SELECT count() FROM system.tables WHERE database = 'atc_sim' AND name IN ('session_owner', 'track', 'events', 'track_points')"))
            // V4: the old rows, with sim time in milliseconds
            val old = store.detail(c1)!!
            assertEquals(12.5, old.track.single().t); assertEquals("AXM1", old.track.single().cs)
            assertEquals(13.0, old.events.single().t); assertEquals("hello", old.events.single().text)
            // V5: the cmd_log JSON became log rows, and the column is gone
            assertEquals(listOf(LogRowDto(0, "t", 1000, 6), LogRowDto(1, "c", callsign = "AXM1", text = "descend via star"), LogRowDto(2, "t", 4000, 3)), old.log)
            assertEquals(0, old.meta.simVersion)
            // V7: everything recorded before there was a choice of airport was at WMKK
            assertEquals("WMKK", old.meta.airport)
            assertEquals("0\n", admin("SELECT count() FROM system.columns WHERE database = 'atc_sim' AND table = 'sessions' AND name = 'cmd_log'"))
            assertEquals(if (preFlyway) "1\tBASELINE\t1\n2\tSQL\t1\n3\tSQL\t1\n4\tSQL\t1\n5\tSQL\t1\n6\tSQL\t1\n7\tSQL\t1\n8\tSQL\t1\n9\tJDBC\t1\n10\tSQL\t1\n11\tJDBC\t1\n" else "1\tSQL\t1\n2\tSQL\t1\n3\tSQL\t1\n4\tSQL\t1\n5\tSQL\t1\n6\tSQL\t1\n7\tSQL\t1\n8\tSQL\t1\n9\tJDBC\t1\n10\tSQL\t1\n11\tJDBC\t1\n",
                admin("SELECT version, type, toUInt8(success) FROM atc_sim.flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank"))
            if (!preFlyway) assertEquals("", admin("SELECT name FROM system.columns WHERE database = 'atc_sim' AND table != 'flyway_schema_history' AND type LIKE 'Nullable%'"))

            val sid = "browser-sid-1"
            val id = "6f1c7a52-2c43-4bb0-9b51-0a1f6d3e9c11"
            val meta = SessionMetaDto(id, "build", "training", "approach", timed = false, seed = null, rngSeed = 42, startedAt = 1_765_000_000_123,
                durationS = 4.0, score = 5, grade = "B", simVersion = SIM_VERSION, parentSessionId = "6f1c7a52-2c43-4bb0-9b51-0a1f6d3e9c21", forkTMs = 120_000, airport = "WSSS")
            store.write(sid, UploadDto(meta, log = listOf(LogRowDto(0, "t", 1000, 5), LogRowDto(1, "c", callsign = "MAS1", text = "H270", nlu = "[]"), LogRowDto(2, "t", 1000, 2))))
            store.write(sid, UploadDto(meta,
                log = listOf(LogRowDto(2, "t", 1000, 9)), // the last tick run grew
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
            assertEquals(listOf(5, 0, 9), d.log.map { it.n }); assertEquals("H270", d.log[1].text); assertEquals("[]", d.log[1].nlu)
            assertTrue(store.list("someone-else").isEmpty())

            // a login claims the browser's sessions (user_id on the row); the anonymous list then no longer shows them
            assertEquals(0, store.userOf(id))
            store.write(sid, UploadDto(meta), 42)
            assertEquals(42, store.userOf(id))
            store.attach(sid, 77) // the other session becomes 77's; the claimed one keeps 42
            assertEquals(42, store.userOf(id))
            assertEquals(77, store.userOf("6f1c7a52-2c43-4bb0-9b51-0a1f6d3e9c12"))
            assertEquals(listOf(id), store.listUser(42).map { it.sessionId })
            assertEquals(1, store.listUser(77).size)
            assertEquals(777, store.listUser(77).single().seed)
            assertTrue(store.list(sid).isEmpty())
        }
    }
}
