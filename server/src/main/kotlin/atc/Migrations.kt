package atc

import java.security.MessageDigest

/**
 * One numbered schema change for the history database: db/clickhouse/NNN_name.sql, listed in order in
 * db/clickhouse/index.txt. Statements are separated by ';' at a line end. ClickHouse DDL is not transactional, so a
 * migration must be safe to run again (IF NOT EXISTS, ADD COLUMN IF NOT EXISTS): it is recorded only after its last
 * statement, and a failure part-way retries it whole at the next start.
 */
class Migration(val version: Int, val name: String, val sql: String) {
    val checksum: String = MessageDigest.getInstance("SHA-256").digest(sql.toByteArray()).joinToString("") { "%02x".format(it) }

    val statements: List<String>
        get() = sql.lines().filterNot { it.trimStart().startsWith("--") }.joinToString("\n")
            .split(Regex(";\\s*(\\n|$)")).map { it.trim() }.filter { it.isNotEmpty() }

    companion object {
        private const val DIR = "db/clickhouse"
        private val NAME = Regex("(\\d{3})_[a-z0-9_]+")

        fun load(): List<Migration> = resourceText("$DIR/index.txt").orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }.map { n ->
            val v = NAME.matchEntire(n)?.groupValues?.get(1)?.toInt() ?: error("bad migration name $n")
            Migration(v, n, resourceText("$DIR/$n.sql") ?: error("missing $DIR/$n.sql"))
        }.also { ms -> check(ms.map { it.version } == (1..ms.size).toList()) { "migrations must be numbered 001, 002, … in order" } }
    }
}

/** Applies [Migration]s in order, each once, recording them in schema_migrations. */
class Migrator(private val db: Db) {
    interface Db {
        fun exec(sql: String)
        /** version → checksum of every applied migration. */
        fun applied(): Map<Int, String>
        fun record(m: Migration)
    }

    /** Returns the versions it applied. Refuses to go on if an applied migration's file was edited since. */
    fun migrate(all: List<Migration>): List<Int> {
        db.exec(TABLE)
        val done = db.applied()
        for (m in all) done[m.version]?.let { check(it == m.checksum) { "migration ${m.name} was changed after it was applied; add a new one instead" } }
        return all.filter { it.version !in done }.map { m ->
            m.statements.forEach(db::exec)
            db.record(m)
            m.version
        }
    }

    companion object {
        const val TABLE = "CREATE TABLE IF NOT EXISTS atc_sim.schema_migrations (version UInt32, name String, checksum FixedString(64), " +
            "applied_at DateTime64(3, 'UTC')) ENGINE = MergeTree ORDER BY version"
    }
}
