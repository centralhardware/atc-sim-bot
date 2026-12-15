package atc

import kotlinx.serialization.json.*
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/** Sessions per page of the HISTORY list. */
const val HISTORY_PAGE = 50

/** Where finished and running sessions are kept for the history viewer. */
interface HistoryStore {
    fun write(sid: String, up: UploadDto)
    /** A page of [sid]'s sessions, newest first, started before [beforeMs] when given (summaries, no log). */
    fun list(sid: String, limit: Int = HISTORY_PAGE, beforeMs: Long? = null): List<SessionMetaDto>
    /** The sid that owns session [id], or null if there is no such session. */
    fun owner(id: String): String?
    fun detail(id: String): SessionDetailDto?
    fun trackRows(id: String): Long

    companion object {
        /** ClickHouse from CH_URL / CH_USER / CH_PASSWORD; null (history off) when not configured. */
        fun fromEnv(): HistoryStore? {
            val url = System.getenv("CH_URL")?.takeIf { it.isNotBlank() } ?: return null
            return ClickHouseHistory(url.trimEnd('/'), System.getenv("CH_USER").orEmpty(), System.getenv("CH_PASSWORD").orEmpty())
                .also { s -> Thread { runCatching { s.migrate() }.onFailure { System.err.println("history migrations: ${it.message}") } }.start() }
        }
    }
}

/** For tests: the same contract in memory. */
class MemoryHistory : HistoryStore {
    private val metas = ConcurrentHashMap<String, Pair<String, SessionMetaDto>>()
    private val tracks = ConcurrentHashMap<String, MutableList<TrackRowDto>>()
    private val events = ConcurrentHashMap<String, MutableList<EventRowDto>>()
    override fun write(sid: String, up: UploadDto) {
        val id = up.meta.sessionId
        metas[id] = sid to up.meta
        tracks.getOrPut(id) { mutableListOf() } += up.track
        events.getOrPut(id) { mutableListOf() } += up.events
    }
    override fun list(sid: String, limit: Int, beforeMs: Long?) = metas.values
        .filter { it.first == sid && (beforeMs == null || it.second.startedAt < beforeMs) }.map { it.second.copy(cmdLog = "") }
        .sortedByDescending { it.startedAt }.take(limit)
    override fun owner(id: String) = metas[id]?.first
    override fun detail(id: String) = metas[id]?.let { (_, m) ->
        SessionDetailDto(m, tracks[id].orEmpty().sortedWith(compareBy({ it.t }, { it.cs })), events[id].orEmpty().sortedBy { it.t })
    }
    override fun trackRows(id: String) = tracks[id]?.size?.toLong() ?: 0
}

/** ClickHouse over HTTP: database atc_sim (created by the admin), tables created here if missing. */
class ClickHouseHistory(private val url: String, private val user: String, private val password: String) : HistoryStore {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

    private fun run(query: String, body: String? = null, params: Map<String, String> = emptyMap()): String {
        val qs = (mapOf("query" to query) + params.mapKeys { "param_${it.key}" })
            .entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, Charsets.UTF_8)}" }
        val req = HttpRequest.newBuilder(URI("$url/?$qs")).timeout(Duration.ofSeconds(30))
            .header("X-ClickHouse-User", user).header("X-ClickHouse-Key", password)
            .POST(if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body)).build()
        val r = http.send(req, HttpResponse.BodyHandlers.ofString())
        check(r.statusCode() == 200) { "clickhouse ${r.statusCode()}: ${r.body().take(300)}" }
        return r.body()
    }

    /** Applies pending migrations (db/clickhouse/) and records them in atc_sim.schema_migrations. */
    fun migrate() = Migrator(object : Migrator.Db {
        override fun exec(sql: String) { run(sql) }
        override fun applied() = rows(run("SELECT version, name, checksum FROM atc_sim.schema_migrations ORDER BY version FORMAT JSONEachRow"))
            .associate { it.s("version").toInt() to it.s("checksum") }
        override fun record(m: Migration) {
            val row = buildJsonObject { put("version", m.version); put("name", m.name); put("checksum", m.checksum); put("applied_at", System.currentTimeMillis() / 1000.0) }
            run("INSERT INTO atc_sim.schema_migrations (version, name, checksum, applied_at) FORMAT JSONEachRow", row.toString())
        }
    }).migrate(Migration.load())

    override fun write(sid: String, up: UploadDto) {
        val now = System.currentTimeMillis()
        val m = up.meta
        val meta = buildJsonObject {
            put("sid", sid); put("session_id", m.sessionId); put("build", m.build); put("scenario", m.scenario); put("position", m.position)
            put("timed", m.timed); put("seed", m.seed); put("rng_seed", m.rngSeed)
            put("started_at", m.startedAt / 1000.0); put("updated_at", now / 1000.0)
            put("ended", m.ended); put("end_reason", m.endReason); put("duration_s", m.durationS)
            put("score", m.score); put("landed", m.landed); put("sep_losses", m.sepLosses); put("go_arounds", m.goArounds)
            put("missing_handoffs", m.missingHandoffs); put("grade", m.grade); put("cmd_log", m.cmdLog)
        }
        val rec = now / 1000
        if (up.track.isNotEmpty()) run("INSERT INTO atc_sim.track FORMAT JSONEachRow", up.track.joinToString("\n") { r ->
            buildJsonObject {
                put("session_id", m.sessionId); put("t", r.t); put("callsign", r.cs); put("type", r.type); put("x", r.x); put("y", r.y)
                put("alt", r.alt); put("hdg", r.hdg); put("gs", r.gs); put("vs", r.vs); put("cmd_alt", r.cmdAlt); put("cmd_hdg", r.cmdHdg)
                put("cmd_ias", r.cmdIas); put("phase", r.phase); put("label", r.label); put("rwy", r.rwy); put("route", r.route)
                put("ai", r.ai); put("departure", r.departure); put("emergency", r.emergency); put("recorded_at", rec)
            }.toString()
        })
        if (up.events.isNotEmpty()) run("INSERT INTO atc_sim.events FORMAT JSONEachRow", up.events.joinToString("\n") { e ->
            buildJsonObject {
                put("session_id", m.sessionId); put("t", e.t); put("kind", e.kind); put("source", e.source)
                put("callsigns", JsonArray(e.cs.map(::JsonPrimitive))); put("delta", e.delta); put("reason", e.reason); put("text", e.text)
                put("recorded_at", rec)
            }.toString()
        })
        // the summary last: a session is listed once its rows are in
        run("INSERT INTO atc_sim.sessions FORMAT JSONEachRow", meta.toString())
    }

    private fun rows(out: String) = out.lineSequence().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject }.toList()
    private val JsonObject.s get() = { k: String -> this[k]?.jsonPrimitive?.contentOrNull.orEmpty() }

    private fun meta(o: JsonObject) = SessionMetaDto(
        sessionId = o.s("session_key"), build = o.s("build"), scenario = o.s("scenario"), position = o.s("position"),
        timed = o.s("timed") == "true", seed = o["seed"]?.jsonPrimitive?.longOrNull, rngSeed = o.s("rng_seed").toLongOrNull() ?: 0,
        startedAt = o.s("started_ms").toLongOrNull() ?: 0, ended = o.s("ended") == "true", endReason = o.s("end_reason"),
        durationS = o.s("duration_s").toDoubleOrNull() ?: 0.0, score = o.s("score").toIntOrNull() ?: 0, landed = o.s("landed").toIntOrNull() ?: 0,
        sepLosses = o.s("sep_losses").toIntOrNull() ?: 0, goArounds = o.s("go_arounds").toIntOrNull() ?: 0,
        missingHandoffs = o.s("missing_handoffs").toIntOrNull() ?: 0, grade = o.s("grade"), cmdLog = o.s("cmd_log"),
    )

    private val META_COLS = "toString(session_id) AS session_key, build, scenario, position, timed, seed, rng_seed, " +
        "toUnixTimestamp64Milli(started_at) AS started_ms, ended, end_reason, duration_s, score, landed, sep_losses, go_arounds, missing_handoffs, grade"

    override fun list(sid: String, limit: Int, beforeMs: Long?) = rows(run(
        "SELECT $META_COLS FROM atc_sim.sessions FINAL WHERE sid = {sid:String} AND started_at < fromUnixTimestamp64Milli({before:Int64}, 'UTC') " +
            "ORDER BY started_at DESC LIMIT {n:UInt32} FORMAT JSONEachRow",
        params = mapOf("sid" to sid, "n" to limit.toString(), "before" to (beforeMs ?: Long.MAX_VALUE / 2).toString()),
    )).map(::meta)

    override fun owner(id: String): String? = rows(run(
        "SELECT sid FROM atc_sim.sessions FINAL WHERE session_id = {id:UUID} LIMIT 1 FORMAT JSONEachRow", params = mapOf("id" to id),
    )).firstOrNull()?.s?.invoke("sid")

    override fun detail(id: String): SessionDetailDto? {
        val p = mapOf("id" to id)
        val m = rows(run("SELECT $META_COLS, cmd_log FROM atc_sim.sessions FINAL WHERE session_id = {id:UUID} LIMIT 1 FORMAT JSONEachRow", params = p))
            .firstOrNull()?.let(::meta) ?: return null
        val track = rows(run("SELECT t, callsign, type, x, y, alt, hdg, gs, vs, cmd_alt, cmd_hdg, cmd_ias, phase, label, rwy, route, ai, departure, emergency " +
            "FROM atc_sim.track WHERE session_id = {id:UUID} ORDER BY t, callsign FORMAT JSONEachRow", params = p)).map { o ->
            fun i(k: String) = o.s(k).toDoubleOrNull()?.toInt() ?: 0
            TrackRowDto(o.s("t").toDouble(), o.s("callsign"), o.s("type"), o.s("x").toDouble(), o.s("y").toDouble(), i("alt"), i("hdg"), i("gs"),
                i("vs"), i("cmd_alt"), i("cmd_hdg"), i("cmd_ias"), o.s("phase"), o.s("label"), o.s("rwy"), o.s("route"),
                o.s("ai") == "true", o.s("departure") == "true", o.s("emergency"))
        }
        val events = rows(run("SELECT t, kind, source, callsigns, delta, reason, text FROM atc_sim.events WHERE session_id = {id:UUID} ORDER BY t FORMAT JSONEachRow", params = p)).map { o ->
            EventRowDto(o.s("t").toDouble(), o.s("kind"), o.s("source"), o["callsigns"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
                o.s("delta").toIntOrNull() ?: 0, o.s("reason"), o.s("text"))
        }
        return SessionDetailDto(m, track, events)
    }

    override fun trackRows(id: String): Long = rows(run(
        "SELECT count() AS n FROM atc_sim.track WHERE session_id = {id:UUID} FORMAT JSONEachRow", params = mapOf("id" to id),
    )).firstOrNull()?.s?.invoke("n")?.toLongOrNull() ?: 0
}
