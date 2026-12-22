package atc

import kotlinx.serialization.json.*
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import org.flywaydb.core.Flyway
import java.util.concurrent.ConcurrentHashMap

/** The UUID column default: no parent session. */
const val ZERO_UUID = "00000000-0000-0000-0000-000000000000"

/** Sessions per page of the HISTORY list. */
const val HISTORY_PAGE = 50

/** Where finished and running sessions are kept for the history viewer. */
interface HistoryStore {
    /** Writes an upload; [userId] (0 = anonymous) is stored on the session row: the caller checks it may write it. */
    fun write(sid: String, up: UploadDto, userId: Long = 0)
    /** A page of [sid]'s anonymous (unclaimed) sessions, newest first, started before [beforeMs] when given (summaries, no log). */
    fun list(sid: String, limit: Int = HISTORY_PAGE, beforeMs: Long? = null): List<SessionMetaDto>
    /** The sid that owns session [id], or null if there is no such session. */
    fun owner(id: String): String?
    fun detail(id: String): SessionDetailDto?
    fun trackRows(id: String): Long
    /** The Telegram user session [id] belongs to; 0 = none (anonymous: its sid owns it). */
    fun userOf(id: String): Long
    /** Gives every anonymous session of browser [sid] to [userId] (on login); claimed ones keep their user. */
    fun attach(sid: String, userId: Long)
    /** A page of [userId]'s sessions, like [list]. */
    fun listUser(userId: Long, limit: Int = HISTORY_PAGE, beforeMs: Long? = null): List<SessionMetaDto>

    companion object {
        /** ClickHouse from CH_URL / CH_USER / CH_PASSWORD; null (history off) when not configured. */
        fun fromEnv(): ClickHouseHistory? {
            val url = System.getenv("CH_URL")?.takeIf { it.isNotBlank() } ?: return null
            return ClickHouseHistory(url.trimEnd('/'), System.getenv("CH_USER").orEmpty(), System.getenv("CH_PASSWORD").orEmpty())
        }
    }
}

/** For tests: the same contract in memory. */
class MemoryHistory : HistoryStore {
    private val metas = ConcurrentHashMap<String, Pair<String, SessionMetaDto>>()
    private val tracks = ConcurrentHashMap<String, MutableList<TrackRowDto>>()
    private val events = ConcurrentHashMap<String, MutableList<EventRowDto>>()
    private val logs = ConcurrentHashMap<String, java.util.TreeMap<Int, LogRowDto>>()
    override fun write(sid: String, up: UploadDto, userId: Long) {
        val id = up.meta.sessionId
        if (userId != 0L) users.putIfAbsent(id, userId)
        metas[id] = sid to up.meta
        tracks.getOrPut(id) { mutableListOf() } += up.track
        events.getOrPut(id) { mutableListOf() } += up.events
        val l = logs.getOrPut(id) { java.util.TreeMap() }
        synchronized(l) { up.log.forEach { r -> if ((l[r.seq]?.n ?: -1) <= r.n) l[r.seq] = r } }
    }
    override fun list(sid: String, limit: Int, beforeMs: Long?) = metas.values
        .filter { it.first == sid && !users.containsKey(it.second.sessionId) && (beforeMs == null || it.second.startedAt < beforeMs) }.map { it.second }
        .sortedByDescending { it.startedAt }.take(limit)
    override fun owner(id: String) = metas[id]?.first
    override fun detail(id: String) = metas[id]?.let { (_, m) ->
        SessionDetailDto(m, tracks[id].orEmpty().sortedWith(compareBy({ it.t }, { it.cs })), events[id].orEmpty().sortedBy { it.t },
            logs[id]?.let { l -> synchronized(l) { l.values.toList() } }.orEmpty())
    }
    override fun trackRows(id: String) = tracks[id]?.size?.toLong() ?: 0
    private val users = ConcurrentHashMap<String, Long>()
    override fun userOf(id: String) = users[id] ?: 0L
    override fun attach(sid: String, userId: Long) = metas.filter { it.value.first == sid }.keys.forEach { users.putIfAbsent(it, userId) }
    override fun listUser(userId: Long, limit: Int, beforeMs: Long?) = metas.filter { users[it.key] == userId }.values
        .filter { beforeMs == null || it.second.startedAt < beforeMs }.map { it.second }
        .sortedByDescending { it.startedAt }.take(limit)
}

/**
 * ClickHouse over HTTP: database atc_sim (created by the admin). The schema is Flyway's (db/clickhouse/V*__*.sql),
 * applied over JDBC at startup; reads and writes use the HTTP interface with query parameters.
 */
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

    /**
     * Applies pending Flyway migrations to atc_sim (history table atc_sim.flyway_schema_history). Tables made before
     * Flyway (the same three, created at startup by earlier builds) are baselined as V1 instead of failing; on an empty
     * database the baseline is skipped and V1 runs.
     */
    fun migrate(target: String? = null) {
        Flyway.configure()
            .apply { if (target != null) target(target) }
            .javaMigrations(*DATA_MIGRATIONS.onEach { m -> m.insert = { q, body -> run(q, body) } }.toTypedArray())
            // builds before V9 loaded the airports with a repeatable migration from files
            .ignoreMigrationPatterns("*:future", "repeatable:missing")
            .baselineOnMigrate(true)
            .baselineVersion("1")
            .baselineDescription("tables created before Flyway")
            .dataSource("jdbc:clickhouse:$url/atc_sim", user, password)
            .locations("classpath:db/clickhouse")
            .defaultSchema("atc_sim")
            .schemas("atc_sim")
            .createSchemas(false)
            .load()
            .migrate()
    }

    /** The scenarios in the database, at the newest revision: id → JSON. */
    fun scenarios(): List<Pair<String, String>> = rows(run(ScenarioRows.LATEST)).map { it.s("id") to it.s("body") }

    /** Every airport in the database, at its newest revision. */
    fun airports(): List<AirportData> = rows(run(AirportTables.LATEST)).map { o ->
        val icao = o.s("icao"); val p = mapOf("icao" to icao, "rev" to o.s("latest"))
        AirportTables.read(icao) { table -> rows(run(AirportTables.select(table), params = p)) }
    }

    override fun write(sid: String, up: UploadDto, userId: Long) {
        val now = System.currentTimeMillis()
        val m = up.meta
        val meta = buildJsonObject {
            put("sid", sid)
            put("session_id", m.sessionId)
            put("build", m.build)
            put("scenario", m.scenario)
            put("position", m.position)
            put("timed", m.timed)
            put("seed", m.seed ?: 0L)
            put("rng_seed", m.rngSeed)
            put("started_at", m.startedAt / 1000.0)
            put("updated_at", now / 1000.0)
            put("ended", m.ended)
            put("end_reason", m.endReason)
            put("duration_s", m.durationS)
            put("score", m.score)
            put("landed", m.landed)
            put("sep_losses", m.sepLosses)
            put("go_arounds", m.goArounds)
            put("missing_handoffs", m.missingHandoffs)
            put("grade", m.grade)
            put("sim_version", m.simVersion)
            put("parent_session_id", m.parentSessionId.ifEmpty { ZERO_UUID })
            put("fork_t_ms", m.forkTMs)
            put("user_id", userId)
            put("airport", m.airport)
        }
        val rec = now / 1000
        if (up.track.isNotEmpty()) run(INSERT_TRACK, up.track.joinToString("\n") { r ->
            buildJsonObject {
                put("session_id", m.sessionId)
                put("t_ms", Math.round(r.t * 1000))
                put("callsign", r.cs)
                put("type", r.type)
                put("x", r.x)
                put("y", r.y)
                put("alt", r.alt)
                put("hdg", r.hdg)
                put("gs", r.gs)
                put("vs", r.vs)
                put("cmd_alt", r.cmdAlt)
                put("cmd_hdg", r.cmdHdg)
                put("cmd_ias", r.cmdIas)
                put("phase", r.phase)
                put("label", r.label)
                put("rwy", r.rwy)
                put("route", r.route)
                put("ai", r.ai)
                put("departure", r.departure)
                put("emergency", r.emergency)
                put("recorded_at", rec)
            }.toString()
        })
        if (up.events.isNotEmpty()) run(INSERT_EVENTS, up.events.joinToString("\n") { e ->
            buildJsonObject {
                put("session_id", m.sessionId)
                put("t_ms", Math.round(e.t * 1000))
                put("kind", e.kind)
                put("source", e.source)
                put("callsigns", JsonArray(e.cs.map(::JsonPrimitive)))
                put("delta", e.delta)
                put("reason", e.reason)
                put("text", e.text)
                put("recorded_at", rec)
            }.toString()
        })
        // the summary last: a session is listed once its rows are in
        if (up.log.isNotEmpty()) run(INSERT_LOG, up.log.joinToString("\n") { r ->
            buildJsonObject {
                put("session_id", m.sessionId)
                put("seq", r.seq)
                put("kind", r.kind)
                put("dt_ms", r.dtMs)
                put("n", r.n)
                put("callsign", r.callsign)
                put("text", r.text)
                put("nlu", r.nlu)
                put("recorded_at", rec)
            }.toString()
        })
        run(INSERT_SESSION, meta.toString())
    }

    private fun rows(out: String) = out.lineSequence().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject }.toList()
    private val JsonObject.s get() = { k: String -> this[k]?.jsonPrimitive?.contentOrNull.orEmpty() }

    private fun meta(o: JsonObject) = SessionMetaDto(
        sessionId = o.s("session_key"),
        build = o.s("build"),
        scenario = o.s("scenario"),
        position = o.s("position"),
        timed = o.s("timed") == "true",
        seed = o.s("seed").toLongOrNull()?.takeIf { it != 0L },
        rngSeed = o.s("rng_seed").toLongOrNull() ?: 0,
        startedAt = o.s("started_ms").toLongOrNull() ?: 0,
        ended = o.s("ended") == "true",
        endReason = o.s("end_reason"),
        durationS = o.s("duration_s").toDoubleOrNull() ?: 0.0,
        score = o.s("score").toIntOrNull() ?: 0,
        landed = o.s("landed").toIntOrNull() ?: 0,
        sepLosses = o.s("sep_losses").toIntOrNull() ?: 0,
        goArounds = o.s("go_arounds").toIntOrNull() ?: 0,
        missingHandoffs = o.s("missing_handoffs").toIntOrNull() ?: 0,
        grade = o.s("grade"),
        simVersion = o.s("sim_version").toIntOrNull() ?: 0,
        parentSessionId = o.s("parent_key").takeIf { it != ZERO_UUID }.orEmpty(),
        forkTMs = o.s("fork_t_ms").toLongOrNull() ?: 0,
        airport = o.s("airport").ifEmpty { DEFAULT_AIRPORT },
    )

    override fun list(sid: String, limit: Int, beforeMs: Long?) = rows(run(
        LIST_SESSIONS,
        params = mapOf("sid" to sid, "n" to limit.toString(), "before" to (beforeMs ?: Long.MAX_VALUE / 2).toString()),
    )).map(::meta)

    override fun owner(id: String): String? =
        rows(run(SESSION_OWNER, params = mapOf("id" to id))).firstOrNull()?.s?.invoke("sid")

    override fun detail(id: String): SessionDetailDto? {
        val p = mapOf("id" to id)
        val m = rows(run(SESSION_DETAIL, params = p)).firstOrNull()?.let(::meta) ?: return null
        val track = rows(run(SESSION_TRACK, params = p)).map { o ->
            fun i(k: String) = o.s(k).toDoubleOrNull()?.toInt() ?: 0
            TrackRowDto(
                t = o.s("t_ms").toLong() / 1000.0, cs = o.s("callsign"), type = o.s("type"), x = o.s("x").toDouble(), y = o.s("y").toDouble(),
                alt = i("alt"), hdg = i("hdg"), gs = i("gs"), vs = i("vs"), cmdAlt = i("cmd_alt"), cmdHdg = i("cmd_hdg"), cmdIas = i("cmd_ias"),
                phase = o.s("phase"), label = o.s("label"), rwy = o.s("rwy"), route = o.s("route"),
                ai = o.s("ai") == "true", departure = o.s("departure") == "true", emergency = o.s("emergency"),
            )
        }
        val events = rows(run(SESSION_EVENTS, params = p)).map { o ->
            EventRowDto(
                t = o.s("t_ms").toLong() / 1000.0, kind = o.s("kind"), source = o.s("source"),
                cs = o["callsigns"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
                delta = o.s("delta").toIntOrNull() ?: 0, reason = o.s("reason"), text = o.s("text"),
            )
        }
        val log = rows(run(SESSION_LOG, params = p)).map { o ->
            LogRowDto(
                seq = o.s("seq").toInt(), kind = o.s("kind"), dtMs = o.s("dt_ms").toIntOrNull() ?: 0, n = o.s("n").toIntOrNull() ?: 0,
                callsign = o.s("callsign"), text = o.s("text"), nlu = o.s("nlu"),
            )
        }
        return SessionDetailDto(m, track, events, log)
    }

    override fun trackRows(id: String): Long =
        rows(run(TRACK_ROWS, params = mapOf("id" to id))).firstOrNull()?.s?.invoke("n")?.toLongOrNull() ?: 0

    override fun userOf(id: String): Long =
        rows(run(SESSION_OWNER, params = mapOf("id" to id))).firstOrNull()?.s?.invoke("user_id")?.toLongOrNull() ?: 0

    override fun attach(sid: String, userId: Long) {
        run(ATTACH_SID, params = mapOf("sid" to sid, "u" to userId.toString()))
    }

    override fun listUser(userId: Long, limit: Int, beforeMs: Long?) = rows(run(
        LIST_USER_SESSIONS,
        params = mapOf("u" to userId.toString(), "n" to limit.toString(), "before" to (beforeMs ?: Long.MAX_VALUE / 2).toString()),
    )).map(::meta)

    companion object {
        private val META_COLUMNS = """
            toString(session_id) AS session_key,
            build,
            scenario,
            position,
            timed,
            seed,
            rng_seed,
            toUnixTimestamp64Milli(started_at) AS started_ms,
            ended,
            end_reason,
            duration_s,
            score,
            landed,
            sep_losses,
            go_arounds,
            missing_handoffs,
            grade,
            sim_version,
            toString(parent_session_id) AS parent_key,
            fork_t_ms,
            airport
        """.trimIndent().replace("\n", "\n    ")

        val INSERT_SESSION = """
            INSERT INTO atc_sim.sessions
            FORMAT JSONEachRow
        """.trimIndent()

        val INSERT_TRACK = """
            INSERT INTO atc_sim.plane_track
            FORMAT JSONEachRow
        """.trimIndent()

        val INSERT_LOG = """
            INSERT INTO atc_sim.run_log
            FORMAT JSONEachRow
        """.trimIndent()

        val SESSION_LOG = """
            SELECT
                seq,
                kind,
                dt_ms,
                n,
                callsign,
                text,
                nlu
            FROM atc_sim.run_log FINAL
            WHERE session_id = {id:UUID}
            ORDER BY seq
            FORMAT JSONEachRow
        """.trimIndent()

        val INSERT_EVENTS = """
            INSERT INTO atc_sim.session_events
            FORMAT JSONEachRow
        """.trimIndent()

        val LIST_SESSIONS = """
            |SELECT
            |    $META_COLUMNS
            |FROM atc_sim.sessions FINAL
            |WHERE sid = {sid:String}
            |  AND user_id = 0
            |  AND started_at < fromUnixTimestamp64Milli({before:Int64}, 'UTC')
            |ORDER BY started_at DESC
            |LIMIT {n:UInt32}
            |FORMAT JSONEachRow
        """.trimMargin()

        val SESSION_OWNER = """
            SELECT
                sid,
                user_id
            FROM atc_sim.sessions FINAL
            WHERE session_id = {id:UUID}
            LIMIT 1
            FORMAT JSONEachRow
        """.trimIndent()

        val SESSION_DETAIL = """
            |SELECT
            |    $META_COLUMNS
            |FROM atc_sim.sessions FINAL
            |WHERE session_id = {id:UUID}
            |LIMIT 1
            |FORMAT JSONEachRow
        """.trimMargin()

        val SESSION_TRACK = """
            SELECT
                t_ms,
                callsign,
                type,
                x,
                y,
                alt,
                hdg,
                gs,
                vs,
                cmd_alt,
                cmd_hdg,
                cmd_ias,
                phase,
                label,
                rwy,
                route,
                ai,
                departure,
                emergency
            FROM atc_sim.plane_track
            WHERE session_id = {id:UUID}
            ORDER BY t_ms, callsign
            FORMAT JSONEachRow
        """.trimIndent()

        val SESSION_EVENTS = """
            SELECT
                t_ms,
                kind,
                source,
                callsigns,
                delta,
                reason,
                text
            FROM atc_sim.session_events
            WHERE session_id = {id:UUID}
            ORDER BY t_ms
            FORMAT JSONEachRow
        """.trimIndent()

        val TRACK_ROWS = """
            SELECT
                count() AS n
            FROM atc_sim.plane_track
            WHERE session_id = {id:UUID}
            FORMAT JSONEachRow
        """.trimIndent()

        /** Re-inserts the browser's anonymous sessions (their latest rows) with the user and a newer updated_at. */
        val ATTACH_SID = """
            |INSERT INTO atc_sim.sessions
            |(
            |    sid,
            |    session_id,
            |    build,
            |    scenario,
            |    position,
            |    timed,
            |    seed,
            |    rng_seed,
            |    started_at,
            |    updated_at,
            |    ended,
            |    end_reason,
            |    duration_s,
            |    score,
            |    landed,
            |    sep_losses,
            |    go_arounds,
            |    missing_handoffs,
            |    grade,
            |    sim_version,
            |    parent_session_id,
            |    fork_t_ms,
            |    user_id,
            |    airport
            |)
            |SELECT
            |    sid,
            |    session_id,
            |    build,
            |    scenario,
            |    position,
            |    timed,
            |    seed,
            |    rng_seed,
            |    started_at,
            |    greatest(updated_at, now64(3, 'UTC')),
            |    ended,
            |    end_reason,
            |    duration_s,
            |    score,
            |    landed,
            |    sep_losses,
            |    go_arounds,
            |    missing_handoffs,
            |    grade,
            |    sim_version,
            |    parent_session_id,
            |    fork_t_ms,
            |    {u:Int64},
            |    airport
            |FROM atc_sim.sessions FINAL
            |WHERE sid = {sid:String}
            |  AND user_id = 0
        """.trimMargin()

        val LIST_USER_SESSIONS = """
            |SELECT
            |    $META_COLUMNS
            |FROM atc_sim.sessions FINAL
            |WHERE user_id = {u:Int64}
            |  AND started_at < fromUnixTimestamp64Milli({before:Int64}, 'UTC')
            |ORDER BY started_at DESC
            |LIMIT {n:UInt32}
            |FORMAT JSONEachRow
        """.trimMargin()

        /** Every query this class sends, for validation. */
        val QUERIES get() = listOf(INSERT_SESSION, INSERT_TRACK, INSERT_EVENTS, INSERT_LOG, SESSION_LOG, LIST_SESSIONS, SESSION_OWNER, SESSION_DETAIL, SESSION_TRACK, SESSION_EVENTS, TRACK_ROWS,
            ATTACH_SID, LIST_USER_SESSIONS) + AirportTables.QUERIES
    }
}
