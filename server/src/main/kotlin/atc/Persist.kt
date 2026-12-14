package atc

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.sql.Connection
import java.sql.DriverManager

/** How a session was started: with the same values and the same log, a restart rebuilds it exactly. */
@Serializable
data class RunSpec(
    val scenario: String?, val departure: Boolean, val seed: Long?, val rngSeed: Long, val timed: Boolean,
    /** The server build that recorded it: a replay is exact only on the same code (a deploy changes spawns, physics…). */
    val build: String = "",
)

/** One step of a session's log: [n] ticks of [dt] seconds, or a controller transmission. */
sealed interface LogEntry {
    data class Ticks(val dt: Double, val n: Int) : LogEntry
    data class Command(val callsign: String?, val text: String) : LogEntry
}

data class SavedRun(val spec: RunSpec, val log: List<LogEntry>)

/**
 * Where running sessions are kept so a server restart doesn't lose them: the start values plus the log of ticks and
 * commands (the sim is deterministic, so replaying the log rebuilds it).
 */
interface SessionStore {
    fun begin(sid: String, spec: RunSpec)
    fun append(sid: String, firstSeq: Int, entries: List<LogEntry>)
    fun end(sid: String)
    /** The session's unfinished run, if any (recent enough to be worth restoring). */
    fun load(sid: String): SavedRun?

    companion object {
        /** Postgres from ATC_DB_URL / ATC_DB_USER / ATC_DB_PASSWORD; null (no persistence) when not configured. */
        fun fromEnv(): SessionStore? {
            val url = System.getenv("ATC_DB_URL")?.takeIf { it.isNotBlank() } ?: return null
            return runCatching { PgSessionStore(url, System.getenv("ATC_DB_USER").orEmpty(), System.getenv("ATC_DB_PASSWORD").orEmpty()) }
                .onFailure { System.err.println("session store unavailable: ${it.message}") }.getOrNull()
        }
    }
}

/** For tests: the same contract in memory. */
class MemorySessionStore : SessionStore {
    private val runs = mutableMapOf<String, RunSpec>()
    private val logs = mutableMapOf<String, MutableList<LogEntry>>()
    @Synchronized override fun begin(sid: String, spec: RunSpec) { runs[sid] = spec; logs[sid] = mutableListOf() }
    @Synchronized override fun append(sid: String, firstSeq: Int, entries: List<LogEntry>) { logs[sid]?.addAll(entries) }
    @Synchronized override fun end(sid: String) { runs.remove(sid); logs.remove(sid) }
    @Synchronized override fun load(sid: String): SavedRun? = runs[sid]?.let { SavedRun(it, logs[sid].orEmpty().toList()) }
}

private val specJson = Json { ignoreUnknownKeys = true }

/** Postgres: one row per run, one row per log entry. One connection, re-opened when it drops. */
class PgSessionStore(private val url: String, private val user: String, private val password: String) : SessionStore {
    private var conn: Connection? = null

    init {
        Class.forName("org.postgresql.Driver")
        withConn { c ->
            c.createStatement().use { st ->
                st.execute("""create table if not exists atc_run (
                    sid text primary key, spec text not null, started timestamptz not null default now(),
                    updated timestamptz not null default now(), ended boolean not null default false)""")
                st.execute("""create table if not exists atc_entry (
                    sid text not null, seq int not null, kind char(1) not null, dt double precision, n int,
                    callsign text, text text, primary key (sid, seq))""")
            }
        }
    }

    @Synchronized private fun <T> withConn(block: (Connection) -> T): T {
        val c = conn?.takeIf { runCatching { it.isValid(2) }.getOrDefault(false) }
            ?: DriverManager.getConnection(url, user, password).also { conn = it }
        return block(c)
    }

    override fun begin(sid: String, spec: RunSpec) = withConn { c ->
        c.prepareStatement("delete from atc_entry where sid = ?").use { it.setString(1, sid); it.executeUpdate() }
        c.prepareStatement("""insert into atc_run (sid, spec) values (?, ?)
            on conflict (sid) do update set spec = excluded.spec, started = now(), updated = now(), ended = false""").use {
            it.setString(1, sid); it.setString(2, specJson.encodeToString(RunSpec.serializer(), spec)); it.executeUpdate()
        }
        Unit
    }

    override fun append(sid: String, firstSeq: Int, entries: List<LogEntry>) = withConn { c ->
        if (entries.isEmpty()) return@withConn
        c.prepareStatement("insert into atc_entry (sid, seq, kind, dt, n, callsign, text) values (?, ?, ?, ?, ?, ?, ?) on conflict do nothing").use { st ->
            entries.forEachIndexed { i, e ->
                st.setString(1, sid); st.setInt(2, firstSeq + i)
                when (e) {
                    is LogEntry.Ticks -> { st.setString(3, "t"); st.setDouble(4, e.dt); st.setInt(5, e.n); st.setNull(6, java.sql.Types.VARCHAR); st.setNull(7, java.sql.Types.VARCHAR) }
                    is LogEntry.Command -> { st.setString(3, "c"); st.setNull(4, java.sql.Types.DOUBLE); st.setNull(5, java.sql.Types.INTEGER); st.setString(6, e.callsign); st.setString(7, e.text) }
                }
                st.addBatch()
            }
            st.executeBatch()
        }
        c.prepareStatement("update atc_run set updated = now() where sid = ?").use { it.setString(1, sid); it.executeUpdate() }
        Unit
    }

    override fun end(sid: String) = withConn { c ->
        c.prepareStatement("update atc_run set ended = true, updated = now() where sid = ?").use { it.setString(1, sid); it.executeUpdate() }
        c.prepareStatement("delete from atc_entry where sid = ?").use { it.setString(1, sid); it.executeUpdate() }
        Unit
    }

    override fun load(sid: String): SavedRun? = withConn { c ->
        val spec = c.prepareStatement("select spec from atc_run where sid = ? and not ended and updated > now() - interval '2 days'").use { st ->
            st.setString(1, sid)
            st.executeQuery().use { rs -> if (rs.next()) specJson.decodeFromString(RunSpec.serializer(), rs.getString(1)) else null }
        } ?: return@withConn null
        val log = c.prepareStatement("select kind, dt, n, callsign, text from atc_entry where sid = ? order by seq").use { st ->
            st.setString(1, sid)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(if (rs.getString(1) == "t") LogEntry.Ticks(rs.getDouble(2), rs.getInt(3)) else LogEntry.Command(rs.getString(4), rs.getString(5)))
                }
            }
        }
        SavedRun(spec, log)
    }
}
