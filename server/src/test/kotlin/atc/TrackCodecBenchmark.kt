package atc

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.testcontainers.DockerClientFactory
import org.testcontainers.clickhouse.ClickHouseContainer
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.random.Random
import kotlin.test.Test

/**
 * Not a check: measures the track table's compressed size for the current order (session_id, t_ms, callsign) and
 * the per-plane order (session_id, callsign, t_ms), with codec variants per column, on recorded sessions. Writes the
 * table to build/bench/track-codecs.txt (CI artifact track-codec-benchmark). Wide parts: compact ones report no per-column sizes.
 */
class TrackCodecBenchmark {
    private val variants = linkedMapOf(
        "t_ms" to listOf("UInt32" to listOf("Delta, ZSTD(3)", "DoubleDelta, ZSTD(3)", "ZSTD(3)")),
        "x" to listOf("Float32" to listOf("ZSTD(3)", "Gorilla, ZSTD(3)", "Delta, ZSTD(3)", "FPC, ZSTD(3)")),
        "y" to listOf("Float32" to listOf("ZSTD(3)", "Gorilla, ZSTD(3)", "Delta, ZSTD(3)", "FPC, ZSTD(3)")),
        "alt" to listOf("Int32" to listOf("ZSTD(3)", "Delta, ZSTD(3)", "DoubleDelta, ZSTD(3)")),
        "hdg" to listOf("UInt16" to listOf("ZSTD(3)", "Delta, ZSTD(3)")),
        "gs" to listOf("UInt16" to listOf("ZSTD(3)", "Delta, ZSTD(3)")),
        "vs" to listOf("Int16" to listOf("ZSTD(3)", "Delta, ZSTD(3)")),
        "recorded_at" to listOf("DateTime('UTC')" to listOf("Delta, ZSTD(3)", "DoubleDelta, ZSTD(3)")),
    )

    private fun colName(c: String, codec: String) = c + "__" + codec.replace(Regex("[^A-Za-z]"), "").lowercase()

    @Test fun measure() {
        assumeTrue(runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false), "no docker")
        // recorded sessions, as uploaded
        val air = Airspace.load()
        val rows = mutableListOf<Pair<String, TrackRowDto>>()
        val recordedAt = mutableMapOf<Int, Long>()
        for ((i, sc) in listOf("peak" to false, "endless" to false, "storm" to false, "quiet" to true).withIndex()) {
            val g = GameCore(air, out = {})
            g.start(g.newSpec(sc.first, if (sc.second) Position.DEPARTURE else Position.APPROACH, null, timed = false, Random(i + 1)))
            val id = "6f1c7a52-2c43-4bb0-9b51-0a1f6d3e9c%02d".format(i)
            val rec = Recorder(g, id, 0)
            repeat(1800) { if (g.running) { g.step(if (it % 300 < 200) 1.0 else 4.0); rec.afterStep() } }
            rec.take(emptyList(), force = true)?.track?.forEach { rows += id to it }
        }
        ClickHouseContainer("clickhouse/clickhouse-server:26.11").withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1").use { ch ->
            ch.start()
            val url = "http://${ch.host}:${ch.getMappedPort(8123)}"
            val http = HttpClient.newHttpClient()
            fun q(sql: String, body: String? = null): String {
                val r = http.send(HttpRequest.newBuilder(URI("$url/?query=" + URLEncoder.encode(sql, Charsets.UTF_8)))
                    .header("X-ClickHouse-User", ch.username).header("X-ClickHouse-Key", ch.password)
                    .POST(if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString())
                check(r.statusCode() == 200) { r.body() }
                return r.body()
            }
            val cols = variants.flatMap { (c, v) -> v.flatMap { (type, codecs) -> codecs.map { "    ${colName(c, it)} $type CODEC($it)" } } }
            val layouts = mapOf("by_time" to "session_id, t_ms__deltazstd, callsign", "by_plane" to "session_id, callsign, t_ms__deltazstd")
            for ((name, order) in layouts) q("CREATE TABLE bench_$name (\n    session_id UUID,\n    callsign LowCardinality(String),\n" +
                cols.joinToString(",\n") + "\n) ENGINE = MergeTree ORDER BY ($order) SETTINGS min_bytes_for_wide_part = 0, min_rows_for_wide_part = 0")
            val body = rows.joinToString("\n") { (id, r) ->
                val tMs = Math.round(r.t * 1000)
                val rec = 1_765_000_000L + (r.t / 30).toLong() * 30
                val vals = mapOf("t_ms" to "$tMs", "x" to "${r.x}", "y" to "${r.y}", "alt" to "${r.alt}", "hdg" to "${r.hdg}", "gs" to "${r.gs}",
                    "vs" to "${r.vs}", "recorded_at" to "$rec")
                "{\"session_id\":\"$id\",\"callsign\":\"${r.cs}\"," +
                    variants.flatMap { (c, v) -> v.flatMap { (_, codecs) -> codecs.map { "\"${colName(c, it)}\":${vals.getValue(c)}" } } }.joinToString(",") + "}"
            }
            for (name in layouts.keys) { q("INSERT INTO bench_$name FORMAT JSONEachRow", body); q("OPTIMIZE TABLE bench_$name FINAL") }
            val sizes = q("SELECT table, name, data_compressed_bytes FROM system.columns WHERE database = 'default' AND table LIKE 'bench_%' FORMAT TSV")
                .lines().filter { it.isNotBlank() }.map { it.split('\t') }.associate { (t, n, b) -> (t.removePrefix("bench_") to n) to b.toLong() }
            val report = buildString {
                appendLine("track codecs: ${rows.size} rows, ${rows.map { it.first }.toSet().size} sessions; compressed bytes")
                appendLine("%-34s %10s %10s".format("column / codec", "by_time", "by_plane"))
                for ((c, v) in variants) for ((_, codecs) in v) for (codec in codecs) {
                    val n = colName(c, codec)
                    appendLine("%-34s %10d %10d".format("$c  $codec", sizes["by_time" to n] ?: -1, sizes["by_plane" to n] ?: -1))
                }
                for (other in listOf("session_id", "callsign")) appendLine("%-34s %10d %10d".format(other, sizes["by_time" to other] ?: -1, sizes["by_plane" to other] ?: -1))
            }
            File("build/bench").apply { mkdirs() }.resolve("track-codecs.txt").writeText(report)
            println(report)
        }
    }
}
