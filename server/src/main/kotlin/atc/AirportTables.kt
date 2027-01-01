package atc

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*
import org.flywaydb.core.api.migration.BaseJavaMigration
import org.flywaydb.core.api.migration.Context
import java.util.zip.CRC32
import kotlin.math.abs

/** One airport's data, as the sim uses it. */
data class AirportData(val airspace: AirspaceDef, val ground: GroundDef, val coastline: CoastlineDef, val notes: Map<String, String> = emptyMap()) {
    val icao get() = airspace.icao

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private fun text(path: String) = resourceText(path) ?: error("$path missing")

        /** Every airport at its newest revision in the airport data migrations, without a database: what a migrated database holds. */
        fun fromMigrations(): List<AirportData> {
            val rows = DATA_MIGRATIONS.map { migrationRows(it.file) }
                .fold(mutableMapOf<String, MutableList<JsonObject>>()) { acc, m -> m.forEach { (t, r) -> acc.getOrPut(t) { mutableListOf() } += r }; acc }
            val latest = rows.getValue(AirportTables.AIRPORTS).groupBy { it.getValue("icao").jsonPrimitive.content }
                .mapValues { (_, r) -> r.maxOf { it.getValue("revision").jsonPrimitive.content.toLong() } }
            return latest.entries.sortedWith(compareBy({ it.key != DEFAULT_AIRPORT }, { it.key })).map { (icao, rev) ->
                AirportTables.read(icao) { t ->
                    rows[t].orEmpty().filter { it.getValue("icao").jsonPrimitive.content == icao && it.getValue("revision").jsonPrimitive.content.toLong() == rev }
                        .sortedBy { it["seq"]?.jsonPrimitive?.content?.toInt() ?: 0 }
                }
            }
        }

        /** The data files (path → text) the browser and [Airspace.load] read, made from [airports]. */
        fun files(airports: List<AirportData>): Map<String, String> = buildMap {
            val sorted = airports.sortedWith(compareBy({ it.icao != DEFAULT_AIRPORT }, { it.icao }))
            put("airports/index.json", json.encodeToString(ListSerializer(AirportInfo.serializer()), sorted.map { AirportInfo(it.icao, it.airspace.iata, it.airspace.city) }))
            for (a in sorted) {
                put("airports/${a.icao}/airspace.json", json.encodeToString(AirspaceDef.serializer(), a.airspace))
                put("airports/${a.icao}/ground.json", json.encodeToString(GroundDef.serializer(), a.ground))
                put("airports/${a.icao}/coastline.json", json.encodeToString(CoastlineDef.serializer(), a.coastline))
            }
        }
    }
}

/** The airport tables (V8__airports.sql): an airport to rows and back. */
object AirportTables {
    const val AIRPORTS = "airports"

    /** Table → its columns besides icao and revision. */
    val COLUMNS: Map<String, List<String>> = mapOf(
        AIRPORTS to listOf("iata", "city", "approach_call", "departure_call", "tower_call", "tower_freqs", "primary_track", "credit", "lat", "lon",
            "ground_attribution", "airline_terminals", "notes"),
        "airport_runways" to listOf("seq", "id", "lat", "lon", "elevation_ft", "end_lat", "end_lon", "active", "loc_lat", "loc_lon", "departure_share"),
        "airport_fixes" to listOf("seq", "name", "lat", "lon", "entry", "approximate"),
        "airport_aircraft_types" to listOf("seq", "code", "vmin", "vmax", "vapp", "climb_fpm", "descent_fpm", "heavy"),
        "airport_airlines" to listOf("seq", "airline", "telephony", "types", "weight", "routes", "number_ranges", "suffix_share"),
        "airport_destinations" to listOf("seq", "destination", "iata", "city", "lat", "lon"),
        "airport_procedures" to listOf("seq", "kind", "name", "runway", "entry", "legs", "transitions", "missed_alt_ft", "missed_fix", "missed_hold_inbound", "missed_hold_turn"),
        "airport_holds" to listOf("seq", "fix", "inbound", "turn", "minutes", "min_alt_ft", "max_alt_ft", "max_kt"),
        "airport_ground_nodes" to listOf("seq", "node", "lat", "lon", "exit_order"),
        "airport_ground_edges" to listOf("seq", "node_a", "node_b", "taxiway"),
        "airport_stands" to listOf("seq", "ref", "lat", "lon", "terminal", "node", "ref_inferred"),
        "airport_shapes" to listOf("seq", "kind", "name", "group_name", "points"),
    )

    /** The newest revision of every airport. */
    val LATEST = """
        SELECT
            icao,
            max(revision) AS latest
        FROM atc_sim.airports
        GROUP BY icao
        ORDER BY icao
        FORMAT JSONEachRow
    """.trimIndent()

    fun insert(table: String) = "INSERT INTO atc_sim.$table\nFORMAT JSONEachRow"

    fun select(table: String): String {
        val cols = COLUMNS.getValue(table)
        return "SELECT\n    " + cols.joinToString(",\n    ") + "\nFROM atc_sim.$table\nWHERE icao = {icao:String}\n  AND revision = {rev:UInt64}\n" +
            (if ("seq" in cols) "ORDER BY seq\n" else "LIMIT 1\n") + "FORMAT JSONEachRow"
    }

    val QUERIES get() = listOf(LATEST) + COLUMNS.keys.flatMap { listOf(insert(it), select(it)) }

    private fun js(v: Any?): JsonElement = when (v) {
        is JsonElement -> v
        null -> JsonNull
        is String -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        is Map<*, *> -> JsonObject(v.entries.associate { it.key.toString() to js(it.value) })
        is List<*> -> JsonArray(v.map(::js))
        else -> error("no column value for $v")
    }

    private fun legs(l: List<StarLegDef>) = l.map { mapOf("fix" to it.fix, "alt_ft" to (it.altFt ?: 0), "speed_kt" to (it.speedKt ?: 0)) }

    /** [a]'s rows by table, columns in the order of [COLUMNS]; the airports row is last. */
    fun rows(a: AirportData, revision: Long): Map<String, List<JsonObject>> {
        val s = a.airspace; val g = a.ground
        val exitOrder = g.exits.withIndex().associate { (i, n) -> n to i + 1 }
        val none = listOf(0, "", 0.0, "")
        val lists: Map<String, List<List<Any?>>> = mapOf(
            "airport_runways" to s.runways.map { val o = s.otherUse[it.id]
                listOf(it.id, it.lat, it.lon, it.elevationFt, it.endLat, it.endLon, o?.active ?: it.active, it.locLat ?: 0.0, it.locLon ?: 0.0, o?.departureShare ?: it.departureShare) },
            "airport_fixes" to s.fixes.map { listOf(it.name, it.lat, it.lon, it.entry, it.approximate) },
            "airport_aircraft_types" to s.types.map { listOf(it.code, it.vmin, it.vmax, it.vapp, it.climbFpm, it.descentFpm, it.heavy) },
            "airport_airlines" to s.airlines.map { listOf(it.icao, it.telephony, it.types, it.weight, it.routes, it.flightNumbers?.ranges.orEmpty(), it.flightNumbers?.suffixShare ?: 0.0) },
            "airport_destinations" to s.airports.map { listOf(it.icao, it.iata, it.city, it.lat, it.lon) },
            "airport_procedures" to s.stars.map { listOf("star", it.name, it.runway, it.entry, legs(it.legs), emptyMap<String, Any>()) + none } +
                s.sids.map { listOf("sid", it.name, it.runway, "", legs(it.legs), emptyMap<String, Any>()) + none } +
                s.approaches.map { listOf("approach", it.name, it.runway, "", legs(it.final), it.transitions.mapValues { (_, l) -> legs(l) },
                    it.missed.altFt, it.missed.fix, it.missed.holdInbound, it.missed.holdTurn) },
            "airport_holds" to s.holds.map { listOf(it.fix, it.inbound, it.turn, it.minutes, it.minAltFt ?: 0, it.maxAltFt ?: 0, it.maxKt ?: 0) },
            "airport_ground_nodes" to g.nodes.map { (n, p) -> listOf(n, p[0], p[1], exitOrder[n] ?: 0) },
            "airport_ground_edges" to g.edges.map { listOf(it[0], it[1], it.getOrElse(2) { "" }) },
            "airport_stands" to g.stands.map { listOf(it.ref, it.lat, it.lon, it.terminal, it.node, it.refInferred) },
            "airport_shapes" to g.runways.map { listOf("runway", it.ref.orEmpty(), "", it.line) } + g.terminals.map { listOf("terminal", it.name, it.group, it.outline) } +
                g.aprons.map { listOf("apron", "", "", it) } + s.closedRunways.map { listOf("closed_runway", it.ref.orEmpty(), "", it.line) } + a.coastline.lines.map { listOf("coastline", "", "", it) },
        )
        fun row(table: String, values: List<Any?>): JsonObject {
            val cols = COLUMNS.getValue(table)
            check(cols.size == values.size) { "$table: ${values.size} values for ${cols.size} columns" }
            return JsonObject(mapOf("icao" to js(a.icao), "revision" to js(revision)) + cols.zip(values.map(::js)))
        }
        return lists.mapValues { (t, l) -> l.mapIndexed { i, v -> row(t, listOf<Any?>(i) + v) } } + (AIRPORTS to listOf(row(AIRPORTS, listOf(
            s.iata, s.city, s.approachCall, s.departureCall, s.towerCall, s.towerFreqs, s.primaryTrack, s.credit, s.arp.lat, s.arp.lon,
            g.attribution, g.airlineTerminals, a.notes))))
    }

    private fun JsonObject.s(k: String) = getValue(k).jsonPrimitive.content
    private fun JsonObject.d(k: String) = s(k).toDouble()
    private fun JsonObject.i(k: String) = s(k).toInt()
    private fun JsonObject.b(k: String) = s(k) == "true"
    private fun JsonObject.map(k: String) = getValue(k).jsonObject.mapValues { it.value.jsonPrimitive.content }
    private fun Int.given() = takeIf { it != 0 }
    private fun Double.given() = takeIf { it != 0.0 }
    private fun points(e: JsonElement) = e.jsonArray.map { p -> p.jsonArray.map { it.jsonPrimitive.double } }
    private fun readLegs(e: JsonElement) = e.jsonArray.map { it.jsonObject }.map { StarLegDef(it.s("fix"), it.i("alt_ft").given(), it.i("speed_kt").given()) }

    /** The airport whose rows (in seq order) [rows] gives by table. */
    fun read(icao: String, rows: (String) -> List<JsonObject>): AirportData {
        val a = rows(AIRPORTS).single()
        val procedures = rows("airport_procedures").groupBy { it.s("kind") }
        val shapes = rows("airport_shapes").groupBy { it.s("kind") }
        val nodes = rows("airport_ground_nodes")
        val allRunways = rows("airport_runways").map { RunwayDef(it.s("id"), it.d("lat"), it.d("lon"), it.i("elevation_ft"), it.d("end_lat"), it.d("end_lon"), it.b("active"),
            it.d("loc_lat").given(), it.d("loc_lon").given(), it.d("departure_share")) }
        // in-use flags on runways against the primary track: the published use of that direction (without any, it is the mirror image)
        val otherUse = allRunways.filter { (it.active || it.departureShare > 0) &&
            abs(angleDiff(Airspace.greatCircleBearing(it.lat, it.lon, it.endLat, it.endLon), a.d("primary_track"))) > 90 }.associate { it.id to RunwayUseDef(it.active, it.departureShare) }
        fun shape(kind: String) = shapes[kind].orEmpty()
        fun runwayLine(o: JsonObject) = GroundRunwayDef(o.s("name").ifEmpty { null }, points(o.getValue("points")))
        return AirportData(
            AirspaceDef(
                icao = icao, iata = a.s("iata"), city = a.s("city"), approachCall = a.s("approach_call"), departureCall = a.s("departure_call"), towerCall = a.s("tower_call"),
                towerFreqs = a.map("tower_freqs"), primaryTrack = a.d("primary_track"), credit = a.s("credit"), arp = LatLon(a.d("lat"), a.d("lon")),
                runways = allRunways.map { if (it.id in otherUse) it.copy(active = false, departureShare = 0.0) else it },
                fixes = rows("airport_fixes").map { FixDef(it.s("name"), it.d("lat"), it.d("lon"), it.b("entry"), it.b("approximate")) },
                types = rows("airport_aircraft_types").map { TypeDef(it.s("code"), it.i("vmin"), it.i("vmax"), it.i("vapp"), it.i("climb_fpm"), it.i("descent_fpm"), it.b("heavy")) },
                airlines = rows("airport_airlines").map { r ->
                    val ranges = r.getValue("number_ranges").jsonArray.map { x -> x.jsonArray.map { it.jsonPrimitive.int } }
                    AirlineDef(r.s("airline"), r.s("telephony"), r.getValue("types").jsonArray.map { it.jsonPrimitive.content }, r.i("weight"),
                        r.map("routes").mapValues { it.value.toInt() }, if (ranges.isEmpty()) null else FlightNumbersDef(ranges, r.d("suffix_share")))
                },
                stars = procedures["star"].orEmpty().map { StarDef(it.s("name"), it.s("entry"), it.s("runway"), readLegs(it.getValue("legs"))) },
                approaches = procedures["approach"].orEmpty().map { r ->
                    ApproachDef(r.s("name"), r.s("runway"), r.getValue("transitions").jsonObject.mapValues { readLegs(it.value) }, readLegs(r.getValue("legs")),
                        MissedDef(r.i("missed_alt_ft"), r.s("missed_fix"), r.d("missed_hold_inbound"), r.s("missed_hold_turn")))
                },
                sids = procedures["sid"].orEmpty().map { SidDef(it.s("name"), it.s("runway"), readLegs(it.getValue("legs"))) },
                airports = rows("airport_destinations").map { AirportDef(it.s("destination"), it.s("iata"), it.s("city"), it.d("lat"), it.d("lon")) },
                holds = rows("airport_holds").map { HoldDef(it.s("fix"), it.d("inbound"), it.s("turn"), it.d("minutes"), it.i("min_alt_ft").given(), it.i("max_alt_ft").given(), it.i("max_kt").given()) },
                closedRunways = shape("closed_runway").map(::runwayLine),
                otherUse = otherUse,
            ),
            GroundDef(
                attribution = a.s("ground_attribution"),
                nodes = nodes.associate { it.s("node") to listOf(it.d("lat"), it.d("lon")) },
                edges = rows("airport_ground_edges").map { listOf(it.s("node_a"), it.s("node_b"), it.s("taxiway")) },
                runways = shape("runway").map(::runwayLine),
                exits = nodes.filter { it.i("exit_order") > 0 }.sortedBy { it.i("exit_order") }.map { it.s("node") },
                stands = rows("airport_stands").map { StandDef(it.s("ref"), it.d("lat"), it.d("lon"), it.s("terminal"), it.s("node"), it.b("ref_inferred")) },
                terminals = shape("terminal").map { OutlineDef(it.s("name"), it.s("group_name"), points(it.getValue("points"))) },
                aprons = shape("apron").map { points(it.getValue("points")) },
                airlineTerminals = a.map("airline_terminals"),
            ),
            CoastlineDef(shape("coastline").map { points(it.getValue("points")) }),
            a.map("notes"),
        )
    }
}

/**
 * The data migrations (airports, scenarios), oldest first: each loads one new revision from its rows file in
 * db/clickhouse/data/ (a "# table" line, then that table's rows as JSONEachRow; the airports table last, so a
 * revision counts once everything else is in). To add or change an airport or a scenario: a new file and a class here.
 */
val DATA_MIGRATIONS: List<RowsMigration> get() = listOf(V9__Airport_data(), V11__Scenario_data(), V12__Dubai(), V13__Belgrade(), V14__Abu_Dhabi(), V15__Doha(), V16__Moscow_Domodedovo(), V17__Istanbul(), V18__St_Petersburg(), V19__Novosibirsk(), V20__Seoul())

/** A rows file by table, in file order. */
fun migrationRows(file: String): Map<String, List<JsonObject>> {
    val text = resourceText("db/clickhouse/data/$file") ?: error("$file missing")
    val out = linkedMapOf<String, MutableList<JsonObject>>(); var table: MutableList<JsonObject>? = null
    for (line in text.lineSequence()) when {
        line.startsWith("# ") -> table = out.getOrPut(line.removePrefix("# ").trim()) { mutableListOf() }
        line.isNotBlank() -> (table ?: error("$file: a row before its table")) += Json.parseToJsonElement(line).jsonObject
    }
    return out
}

abstract class RowsMigration(val file: String) : BaseJavaMigration() {
    /** Where the rows go: (query, body) → ClickHouse; set before migrating. */
    var insert: (query: String, body: String) -> Unit = { _, _ -> error("no database") }
    private val text by lazy { resourceText("db/clickhouse/data/$file") ?: error("$file missing") }

    override fun getChecksum(): Int = CRC32().also { it.update(text.toByteArray()) }.value.toInt()
    override fun canExecuteInTransaction() = false
    override fun migrate(context: Context) {
        for ((table, rows) in migrationRows(file)) if (rows.isNotEmpty()) insert(AirportTables.insert(table), rows.joinToString("\n"))
    }
}

/** Kuala Lumpur, Singapore, Bangkok and Hong Kong, as the files of earlier builds had them. */
@Suppress("ClassName") // Flyway takes the version and description from the name
class V9__Airport_data : RowsMigration("V9__airports.rows")

/** The scenarios of earlier builds' files. */
@Suppress("ClassName")
class V11__Scenario_data : RowsMigration("V11__scenarios.rows")

/** Dubai (OMDB). */
@Suppress("ClassName")
class V12__Dubai : RowsMigration("V12__OMDB.rows")

/** Belgrade (LYBE). */
@Suppress("ClassName")
class V13__Belgrade : RowsMigration("V13__LYBE.rows")

/** Abu Dhabi (OMAA). */
@Suppress("ClassName")
class V14__Abu_Dhabi : RowsMigration("V14__OMAA.rows")

/** Doha (OTHH). */
@Suppress("ClassName")
class V15__Doha : RowsMigration("V15__OTHH.rows")

/** Moscow Domodedovo (UUDD). */
@Suppress("ClassName")
class V16__Moscow_Domodedovo : RowsMigration("V16__UUDD.rows")

/** Istanbul (LTFM). */
@Suppress("ClassName")
class V17__Istanbul : RowsMigration("V17__LTFM.rows")

/** St Petersburg (ULLI). */
@Suppress("ClassName")
class V18__St_Petersburg : RowsMigration("V18__ULLI.rows")

/** Novosibirsk (UNNT). */
@Suppress("ClassName")
class V19__Novosibirsk : RowsMigration("V19__UNNT.rows")

/** Seoul (RKSI). */
@Suppress("ClassName")
class V20__Seoul : RowsMigration("V20__RKSI.rows")

/** The scenarios: id → JSON, in the order the client lists them. */
object ScenarioRows {
    const val LATEST = """SELECT
    id,
    body
FROM atc_sim.scenarios
WHERE revision = (SELECT max(revision) FROM atc_sim.scenarios)
ORDER BY seq
FORMAT JSONEachRow"""

    /** The newest revision in the data migrations, without a database. */
    fun fromMigrations(): List<Pair<String, String>> {
        val rows = DATA_MIGRATIONS.flatMap { migrationRows(it.file)["scenarios"].orEmpty() }
        val rev = rows.maxOf { it.getValue("revision").jsonPrimitive.content.toLong() }
        return rows.filter { it.getValue("revision").jsonPrimitive.content.toLong() == rev }.sortedBy { it.getValue("seq").jsonPrimitive.int }
            .map { it.getValue("id").jsonPrimitive.content to it.getValue("body").jsonPrimitive.content }
    }

    /** As data files: scenarios/index.json and scenarios/<id>.json. */
    fun files(scenarios: List<Pair<String, String>>): Map<String, String> =
        mapOf("scenarios/index.json" to Json.encodeToString(ListSerializer(kotlinx.serialization.serializer<String>()), scenarios.map { it.first })) +
            scenarios.associate { (id, body) -> "scenarios/$id.json" to body }
}
