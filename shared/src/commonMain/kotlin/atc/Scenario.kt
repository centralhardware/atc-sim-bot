package atc

import kotlin.math.roundToInt
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A scenario is pure data (the atc_sim.scenarios table, served as scenarios/<id>.json): the sim reads these numbers and has no
 * per-scenario code paths.
 */
/** A real arrival to replay: spawned at [atS] seconds into the session at its STAR entry [entryFix]. */
@Serializable
data class TimetableEntry(val atS: Double, val callsign: String, val type: String, val origin: String = "", val entryFix: String,
                          val typeInferred: Boolean = false,
                          /** No callsign was broadcast: operator from the aircraft database, flight number generated. */
                          val callsignInferred: Boolean = false,
                          /** How [entryFix] was chosen: "inbound bearing", "origin bearing" or "placeholder". */
                          val entrySource: String = "")

/** A real departure: airborne at [atS] off [runway], leaving the sector towards [exitBearing]. */
@Serializable
data class DepartureEntry(val atS: Double, val callsign: String, val type: String, val runway: String = "", val exitBearing: Double = 0.0)

/** How a recorded timetable is varied per session (seed 0 = the exact recording). */
@Serializable
data class ReplayVariation(
    val timeJitterS: Double = 180.0,
    val dropShare: Double = 0.1,
    val duplicateShare: Double = 0.1,
    val shuffle: Boolean = true,
    val resampleFlightNumbers: Boolean = true,
    /** Chance of using a neighbouring STAR (by entry bearing) instead of the recorded one. */
    val neighbourStarShare: Double = 0.3,
)

@Serializable
data class Scenario(
    val id: String,
    val name: String,
    val description: String,
    /** Only at this airport (recorded traffic); null = anywhere. */
    val airport: String? = null,
    /** Seconds between arrivals at the start and after [rampMinutes]; linear in between. */
    val spawnIntervalStartS: Double,
    val spawnIntervalEndS: Double = spawnIntervalStartS,
    val rampMinutes: Double = 0.0,
    /** ± random jitter on each interval, as a fraction of it. */
    val spawnJitter: Double = 0.3,
    /** Waves: every [wavePeriodS] seconds, [waveSize] arrivals in quick succession (0 = off). */
    val wavePeriodS: Double = 0.0,
    val waveSize: Int = 0,
    val maxTraffic: Int = 8,
    /** Stop spawning after this many arrivals; the session ends when they are all down or gone. */
    val totalArrivals: Int? = null,
    val heavyShare: Double = 0.25,
    val windKtMin: Double = 4.0,
    val windKtMax: Double = 14.0,
    /** Steady wind veer over the session, degrees per minute. */
    val windShiftDegPerMin: Double = 0.0,
    val weatherCells: Int = 1,
    /** Cells in a line across the wind (a squall line) instead of scattered. */
    val weatherLine: Boolean = false,
    /** How the weather develops over the session; empty = from [weatherCells]/[weatherLine]. */
    val weatherPattern: List<WxPhase> = emptyList(),
    val readbackErrorRate: Double = 0.05,
    val emergencyRate: Double = 0.03,
    /** A PAN/MAYDAY is guaranteed on the arrival spawned after this many seconds. */
    val guaranteedEmergencyAtS: Double? = null,
    /** Multiplier on how often pilots call on their own (0 = never). */
    val pilotInitiative: Double = 1.0,
    val scoreMultiplier: Double = 1.0,
    val timeLimitMin: Double? = null,
    /** Score below which the session fails (endless mode). */
    val failScore: Int? = null,
    val tips: Boolean = false,
    /** Arrivals start cleared "descend via STAR" (beginners); else the controller must give it. */
    val autoDescendViaStar: Boolean = false,
    /** Points lost when a pilot call goes unanswered for over a minute (0 = off). */
    val unackedReportPenalty: Int = 1,
    /** Seconds between generated departures when departures are switched on. */
    val departureIntervalS: Double = 150.0,
    /** Departure interval at the end of [rampMinutes] (defaults to [departureIntervalS]: no ramp). */
    val departureIntervalEndS: Double? = null,
    /** Most generated departures in the sector at once (a replayed departure list is not capped). */
    val maxDepartures: Int = 4,
    /** Real departures to replay when departures are on (replaces the generated ones). */
    val departures: List<DepartureEntry> = emptyList(),
    /** Replay real traffic: when set, only these arrivals spawn, at their times (the rate fields are ignored). */
    val timetable: List<TimetableEntry> = emptyList(),
    /** Where real data came from and when it was recorded. */
    val replay: ReplayVariation = ReplayVariation(),
    val source: String? = null,
    val date: String? = null,
) {
    init {
        require(id.matches(Regex("[a-z0-9_-]+"))) { "bad id $id" }
        require(spawnIntervalStartS >= 10 && spawnIntervalEndS >= 10) { "$id: spawn interval too short" }
        require(maxTraffic in 1..30) { "$id: maxTraffic" }
        require(maxDepartures in 1..30) { "$id: maxDepartures" }
        require(departureIntervalS >= 10 && (departureIntervalEndS ?: 10.0) >= 10) { "$id: departure interval too short" }
        require(heavyShare in 0.0..1.0 && readbackErrorRate in 0.0..1.0 && emergencyRate in 0.0..1.0) { "$id: share out of range" }
        require(windKtMin in 0.0..windKtMax) { "$id: wind" }
        require(weatherCells in 0..8) { "$id: weatherCells" }
        require(scoreMultiplier > 0) { "$id: scoreMultiplier" }
    }

    /** Seconds to the next arrival at sim time [t]. */
    fun intervalAt(t: Double): Double {
        if (rampMinutes <= 0) return spawnIntervalEndS
        val k = (t / 60 / rampMinutes).coerceIn(0.0, 1.0)
        return spawnIntervalStartS + (spawnIntervalEndS - spawnIntervalStartS) * k
    }

    /** Seconds to the next generated departure at sim time [t]: ramps with the arrivals over [rampMinutes]. */
    fun departureIntervalAt(t: Double): Double {
        val end = departureIntervalEndS ?: return departureIntervalS
        if (rampMinutes <= 0) return end
        val k = (t / 60 / rampMinutes).coerceIn(0.0, 1.0)
        return departureIntervalS + (end - departureIntervalS) * k
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = false }
        fun parse(text: String): Scenario = json.decodeFromString(serializer(), text)

        /** All scenarios, in the order of scenarios/index.json. */
        val all: List<Scenario> by lazy {
            val index = (AirportSource.text("scenarios/index.json") ?: error("scenarios/index.json not loaded"))
            json.decodeFromString<List<String>>(index).map { id ->
                parse(AirportSource.text("scenarios/$id.json") ?: error("scenarios/$id.json not loaded")).also { check(it.id == id) { "id mismatch $id" } }
            }
        }
        /** The scenarios playable at [icao]. */
        fun at(icao: String) = all.filter { it.airport == null || it.airport == icao }
        fun byId(id: String?) = all.firstOrNull { it.id == id } ?: all.first { it.id == "quiet" }

        /** The classic sim settings, for tests and as a fallback. */
        val CLASSIC = Scenario("classic", "Classic", "", spawnIntervalStartS = 180.0, spawnJitter = 0.33, autoDescendViaStar = true)
    }
}

/**
 * A session's timetable: the recording itself for seed 0, else a variation of it. Spawn times are jittered,
 * ~[ReplayVariation.dropShare] dropped and ~[ReplayVariation.duplicateShare] duplicated (same airline and type),
 * flights shuffled across the recorded slots, flight numbers resampled and STAR entries moved to a neighbour.
 */
fun Scenario.sessionTimetable(seed: Long, air: Airspace): List<TimetableEntry> {
    if (seed == 0L || timetable.isEmpty()) return timetable
    val r = kotlin.random.Random(seed); val v = replay
    val span = timetable.maxOf { it.atS }
    // drop and duplicate a fixed share (±half of it), so the hourly count stays within about ±10%
    fun count(share: Double) = (timetable.size * share * r.nextDouble(0.5, 1.5)).roundToInt()
    val flights = timetable.shuffled(r).drop(count(v.dropShare)).toMutableList()
    repeat(count(v.duplicateShare)) { flights += timetable.random(r).copy(atS = r.nextDouble() * span) }
    val slots = flights.map { it.atS }.sorted()
    if (v.shuffle) flights.shuffle(r)
    val entries = air.stars.map { it.entry }.distinctBy { it.name }.sortedBy { it.pos.bearing() }
    val used = mutableSetOf<String>()
    return flights.mapIndexed { i, f ->
        val icao = f.callsign.takeWhile { it.isLetter() }
        val airline = air.def.airlines.firstOrNull { it.icao == icao && f.callsign.length > icao.length }
        var cs = f.callsign
        if (v.resampleFlightNumbers && airline != null) {
            val fn = airline.flightNumbers ?: FlightNumbersDef(listOf(listOf(1, 999, 1)))
            do {
                var acc = 0; val pick = r.nextInt(fn.ranges.sumOf { it[2] })
                val rg = fn.ranges.first { acc += it[2]; pick < acc }
                val suf = if (r.nextDouble() < fn.suffixShare) ('A' + r.nextInt(26)).toString() else ""
                cs = icao + r.nextInt(rg[0], rg[1] + 1).toString().let { if (suf.isNotEmpty()) it.take(3) else it } + suf
            } while (cs in used)
        }
        while (cs in used) cs += "A"
        used += cs
        var entry = f.entryFix
        val k = entries.indexOfFirst { it.name == entry }
        if (k >= 0 && r.nextDouble() < v.neighbourStarShare) entry = entries[(k + if (r.nextBoolean()) 1 else entries.size - 1) % entries.size].name
        val t = (slots[i] + (r.nextDouble() * 2 - 1) * v.timeJitterS).coerceIn(0.0, span + v.timeJitterS)
        f.copy(atS = t, callsign = cs, entryFix = entry)
    }.sortedBy { it.atS }
}
