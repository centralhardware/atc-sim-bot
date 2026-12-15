package atc

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.fail

/**
 * Guards [SIM_VERSION]: a few scripted sessions (scenarios, approach and departure, weather, commands) are run on the
 * current code and compared, tick by tick, with snapshots stored in src/test/resources/golden. If the behaviour changed
 * and SIM_VERSION was not bumped, a saved or recorded session would replay differently: the test fails. After a bump,
 * the snapshots are regenerated: this test writes the current ones to server/build/golden/ (CI uploads them as the
 * golden-snapshots artifact); copy them into server/src/test/resources/golden/.
 */
class GoldenReplayTest {
    @Serializable data class PlaneSnap(val cs: String, val x: Double, val y: Double, val alt: Double, val ias: Double, val phase: String)
    @Serializable data class ScoreSnap(val t: Double, val delta: Int, val reason: String)
    @Serializable data class Frame(val tick: Int, val planes: List<PlaneSnap>)
    @Serializable data class Snapshot(val sim: Int, val frames: List<Frame>, val score: List<ScoreSnap>)

    private data class Case(val name: String, val spec: RunSpec, val ticks: Int)

    private val cases = listOf(
        Case("peak-approach", RunSpec("peak", departure = false, seed = 7, rngSeed = 11, timed = false), 1200),
        Case("quiet-departure", RunSpec("quiet", departure = true, seed = 3, rngSeed = 5, timed = false), 1200),
        Case("storm-approach", RunSpec("storm", departure = false, seed = 9, rngSeed = 13, timed = true), 1200),
        Case("emergency-approach", RunSpec("emergency", departure = false, seed = 4, rngSeed = 21, timed = false), 900),
    )

    /** Instructions the script gives in turn, every 45 s, to the controlled planes in callsign order. */
    private val script = listOf(
        "descend and maintain 5000", "turn left heading 300", "reduce speed 210", "climb and maintain 9000",
        "turn right heading 090", "descend and maintain 3000", "increase speed 250", "direct to the final approach fix",
    )

    private val json = Json { prettyPrint = true }
    private val air = Airspace.load()

    private fun run(c: Case): Snapshot {
        val core = GameCore(air, out = {}, buildId = "golden")
        val sim = core.start(c.spec)
        val frames = mutableListOf<Frame>()
        var n = 0
        for (tick in 1..c.ticks) {
            if (!core.running) break
            core.step(1.0)
            if (tick % 45 == 0) {
                val mine = sim.planes.filter { !it.ai }.sortedBy { it.callsign }
                if (mine.isNotEmpty()) core.command(mine[n % mine.size].callsign, script[n % script.size])
                n++
            }
            if (tick % 10 == 0) frames += Frame(tick, sim.planes.sortedBy { it.callsign }.map {
                PlaneSnap(it.callsign, it.pos.x.r(3), it.pos.y.r(3), it.alt.r(1), it.ias.r(1), it.phase.toString())
            })
        }
        return Snapshot(SIM_VERSION, frames, sim.scoreEvents.map { ScoreSnap(it.t.r(1), it.delta, it.reason) })
    }

    private fun Double.r(d: Int): Double { var m = 1.0; repeat(d) { m *= 10 }; return Math.round(this * m) / m }

    /** The first difference between [want] and [got] (positions within 0.01 NM, altitude 2 ft, speed 1 kt), or null. */
    private fun diff(want: Snapshot, got: Snapshot): String? {
        if (want.frames.size != got.frames.size) return "the session ran ${got.frames.size} frames, the snapshot has ${want.frames.size}"
        for ((w, g) in want.frames.zip(got.frames)) {
            if (w.planes.map { it.cs } != g.planes.map { it.cs }) return "tick ${w.tick}: planes ${g.planes.map { it.cs }}, snapshot ${w.planes.map { it.cs }}"
            for ((a, b) in w.planes.zip(g.planes)) {
                if (abs(a.x - b.x) > 0.01 || abs(a.y - b.y) > 0.01 || abs(a.alt - b.alt) > 2 || abs(a.ias - b.ias) > 1 || a.phase != b.phase)
                    return "tick ${w.tick} ${a.cs}: now $b, snapshot $a"
            }
        }
        if (want.score.size != got.score.size) return "${got.score.size} score events, snapshot ${want.score.size}"
        for ((a, b) in want.score.zip(got.score)) if (a.delta != b.delta || a.reason != b.reason || abs(a.t - b.t) > 1) return "score event now $b, snapshot $a"
        return null
    }

    @Test fun behaviourMatchesTheSnapshotsOfThisSimVersion() {
        val out = File("build/golden").apply { mkdirs() }
        val problems = mutableListOf<String>()
        // the very first run (no snapshots at all) only writes them; once any exists, every case needs one
        val bootstrap = cases.none { resourceText("golden/${it.name}.json") != null }
        for (c in cases) {
            val got = run(c)
            File(out, "${c.name}.json").writeText(json.encodeToString(Snapshot.serializer(), got))
            val stored = resourceText("golden/${c.name}.json")?.let { json.decodeFromString(Snapshot.serializer(), it) }
            when {
                stored == null -> if (!bootstrap) problems += "${c.name}: no snapshot"
                stored.sim != SIM_VERSION -> problems += "${c.name}: snapshot is for SIM_VERSION ${stored.sim}, now $SIM_VERSION"
                else -> diff(stored, got)?.let { problems += "${c.name}: behaviour changed: bump SIM_VERSION and regenerate the snapshots ($it)" }
            }
        }
        if (problems.isNotEmpty()) fail(problems.joinToString("\n") +
            "\nTo regenerate: copy server/build/golden/*.json (CI artifact golden-snapshots) into server/src/test/resources/golden/.")
    }
}
