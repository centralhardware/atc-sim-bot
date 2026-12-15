package atc

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MigrationsTest {
    private class FakeDb : Migrator.Db {
        val executed = mutableListOf<String>()
        val rows = sortedMapOf<Int, String>()
        override fun exec(sql: String) { executed += sql }
        override fun applied() = rows.toMap()
        override fun record(m: Migration) { rows[m.version] = m.checksum }
    }

    @Test fun theShippedMigrationsLoadInOrderAndAllAreListed() {
        val ms = Migration.load()
        assertEquals(1, ms.first().version)
        val files = File("src/main/resources/db/clickhouse").list { _, n -> n.endsWith(".sql") }!!.map { it.removeSuffix(".sql") }.sorted()
        assertEquals(files, ms.map { it.name }, "every .sql file is in index.txt, in order")
        val first = ms.first().statements
        assertEquals(3, first.size)
        assertTrue(first.all { it.startsWith("CREATE TABLE IF NOT EXISTS atc_sim.") && !it.endsWith(";") })
    }

    @Test fun eachMigrationRunsOnceInOrder() {
        val db = FakeDb()
        val one = Migration(1, "001_a", "CREATE TABLE a;\nCREATE TABLE b;\n")
        val two = Migration(2, "002_c", "-- add c\nALTER TABLE a ADD COLUMN IF NOT EXISTS c UInt8;")
        assertEquals(listOf(1), Migrator(db).migrate(listOf(one)))
        assertEquals(listOf(Migrator.TABLE, "CREATE TABLE a", "CREATE TABLE b"), db.executed)
        db.executed.clear()
        assertEquals(listOf(2), Migrator(db).migrate(listOf(one, two)))
        assertEquals(listOf(Migrator.TABLE, "ALTER TABLE a ADD COLUMN IF NOT EXISTS c UInt8"), db.executed)
        db.executed.clear()
        assertEquals(emptyList(), Migrator(db).migrate(listOf(one, two)))
        assertEquals(listOf(Migrator.TABLE), db.executed)
    }

    @Test fun anEditedAppliedMigrationStopsEverything() {
        val db = FakeDb()
        Migrator(db).migrate(listOf(Migration(1, "001_a", "CREATE TABLE a;")))
        db.executed.clear()
        assertFailsWith<IllegalStateException> {
            Migrator(db).migrate(listOf(Migration(1, "001_a", "CREATE TABLE a2;"), Migration(2, "002_b", "CREATE TABLE b;")))
        }
        assertEquals(listOf(Migrator.TABLE), db.executed)
    }

    @Test fun aFailedMigrationIsNotRecordedAndRunsAgain() {
        val db = object : Migrator.Db by FakeDb() {
            var fail = true
            override fun exec(sql: String) { if (fail && sql == "BOOM") error("ch down") }
        }
        val m = Migration(1, "001_a", "CREATE TABLE a;\nBOOM;")
        assertFailsWith<IllegalStateException> { Migrator(db).migrate(listOf(m)) }
        assertTrue(db.applied().isEmpty())
        db.fail = false
        assertEquals(listOf(1), Migrator(db).migrate(listOf(m)))
    }
}
