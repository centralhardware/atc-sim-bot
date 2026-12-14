package atc

import kotlin.random.Random
import kotlin.test.*

class WeatherTest {
    private fun cell(life: Double = 2400.0) = WeatherCell(Vec(0.0, 0.0), 5.0, List(10) { 1.0 }, peak = 1.0, life = life)

    @Test fun lifecycleGrowsMaturesAndDecays() {
        val c = cell()
        val seen = mutableListOf<CellStage>()
        val intensity = mutableListOf<Double>()
        while (!c.dead) {
            if (seen.lastOrNull() != c.stage) seen += c.stage
            intensity += c.intensity
            c.age += 30.0
        }
        assertEquals(CellStage.entries.toList(), seen)
        // weak at first, peaks in the mature stage, then fades away
        assertTrue(intensity.first() < WxLevel.LIGHT.threshold)
        assertEquals(1.0, intensity.max(), 1e-9)
        assertTrue(intensity.last() < 0.1)
        // levels appear in order and vanish in reverse
        val young = cell().apply { age = 300.0 }
        assertNull(young.contour(WxLevel.HEAVY))
        val mature = cell().apply { age = 1300.0 }
        WxLevel.entries.forEach { assertNotNull(mature.contour(it), "$it") }
        assertTrue(mature.radiusOf(WxLevel.EXTREME) < mature.radiusOf(WxLevel.HEAVY))
        assertTrue(mature.radiusOf(WxLevel.HEAVY) < mature.radiusOf(WxLevel.LIGHT))
        assertEquals(WxLevel.EXTREME, WeatherSystem.levelAt(listOf(mature), Vec(0.0, 0.0)))
        assertNull(WeatherSystem.levelAt(listOf(mature), Vec(20.0, 0.0)))
    }

    private fun run(seed: Long, pattern: List<WxPhase>, minutes: Int, windFrom: Double = 240.0, windKt: Double = 15.0,
                    each: (WeatherSystem) -> Unit = {}): WeatherSystem {
        val w = WeatherSystem(Random(seed), pattern, SECTOR_NM)
        repeat(minutes * 60) { w.tick(1.0, windFrom, windKt); each(w) }
        return w
    }

    private fun snapshot(w: WeatherSystem) = w.cells.map { listOf(it.centre.x, it.centre.y, it.radius, it.intensity, it.age) }

    @Test fun deterministicPerSeed() {
        val p = listOf(WxPhase(0.0, "scattered", 3), WxPhase(20.0, "airmass", 4), WxPhase(40.0, "squall", 5))
        assertEquals(snapshot(run(7, p, 70)), snapshot(run(7, p, 70)))
        assertNotEquals(snapshot(run(7, p, 70)), snapshot(run(8, p, 70)))
    }

    @Test fun patternCalmThenConvectionThenSquall() {
        val p = listOf(WxPhase(0.0, "none"), WxPhase(10.0, "airmass", 4), WxPhase(50.0, "squall", 5))
        var calmMax = 0; var airmassNear = 0; var heavySeen = false; var squallCells = 0
        val w = run(3, p, 90) { w ->
            val t = w.time / 60
            if (t < 10) calmMax = maxOf(calmMax, w.cells.size)
            if (t in 10.0..50.0) airmassNear = maxOf(airmassNear, w.cells.count { it.centre.len() < 40 })
            if (w.cells.any { it.contour(WxLevel.HEAVY) != null }) heavySeen = true
            if (t in 50.0..51.0) squallCells = maxOf(squallCells, w.cells.count { it.centre.len() > 45 })
        }
        assertEquals(0, calmMax, "calm start")
        assertTrue(airmassNear >= 2, "afternoon convection near KUL: $airmassNear")
        assertTrue(heavySeen)
        assertTrue(squallCells >= 4, "squall line upwind: $squallCells")
        assertTrue(w.initiated >= 9)
    }

    @Test fun cellsDriftDownwindAndSplitOrMerge() {
        // wind from 240: cells move towards 060
        val w = WeatherSystem(Random(1), emptyList(), SECTOR_NM)
        val c = WeatherCell(Vec(0.0, 0.0), 5.0, List(10) { 1.0 }, peak = 1.0, life = 3600.0, age = 900.0)
        w.cells += c
        repeat(600) { w.tick(1.0, 240.0, 20.0) }
        assertTrue(c.centre.len() > 1.5, "moved ${c.centre.len()}")
        assertEquals(60.0, c.centre.bearing(), 15.0)
        // across many seeds and an hour of scattered weather, splits and merges both happen
        var splits = 0; var merges = 0
        for (seed in 1L..12L) run(seed, listOf(WxPhase(0.0, "airmass", 8)), 60).let { splits += it.splits; merges += it.merges }
        assertTrue(splits > 0, "splits"); assertTrue(merges > 0, "merges")
    }

    @Test fun simDeterministicWithWeatherOn() {
        // weather on: two sims with one seed evolve identically (traffic and cells)
        fun sim() = Sim(Airspace.load(), Random(5)).apply { windDrifts = false }
        val a = sim(); val b = sim()
        repeat(1200) { a.tick(1.0); b.tick(1.0) }
        assertEquals(a.planes.map { it.callsign to it.pos }, b.planes.map { it.callsign to it.pos })
        assertEquals(snapshot(a.wxSystem!!), snapshot(b.wxSystem!!))
    }

    // ---- what the weather does to the traffic ----

    private val air = Airspace.load()
    private val r32l = air.runway("32L")!!
    private fun sim(seed: Long = 1) = Sim(air, Random(seed)).apply { nextSpawn = 1e9; windKt = 0.0; windDrifts = false; weatherEnabled = false; readbackErrorRate = 0.0; pilotCalls = true }
    private fun plane(sim: Sim, cs: String, pos: Vec, alt: Double, hdg: Double, ias: Double = 250.0) =
        Plane(cs, "x", air.types.getValue("A320"), pos, alt, hdg, ias, air.stars.first()).also {
            sim.planes += it; sim.apply(it, listOf(Cmd.Heading(kotlin.math.round(hdg).toInt().let { h -> if (h == 0) 360 else h }, null)))
        }
    private fun staticCell(at: Vec, peak: Double) = WeatherCell(at, 5.0, List(10) { 1.0 }, peak = peak)

    @Test fun lightAndModerateAreFlownThroughHeavyIsNot() {
        // a moderate-only cell straight ahead: no request, no deviation
        val a = sim(); val p = plane(a, "LT1", Vec(0.0, -40.0), 9000.0, 360.0)
        a.weather += staticCell(Vec(0.0, -30.0), 0.5)
        val calls = mutableListOf<String>()
        repeat(200) { a.tick(1.0).filterIsInstance<Event.PilotCall>().forEach { calls += it.text } }
        assertTrue(calls.none { "weather" in it }, calls.toString())
        assertNotEquals(Phase.DEVIATING, p.phase)
        // an extreme core: the crew asks, and unanswered it turns away on its own before getting in
        val b = sim(); val q = plane(b, "HV1", Vec(0.0, -40.0), 9000.0, 360.0)
        b.weather += staticCell(Vec(0.0, -26.0), 1.0)
        val calls2 = mutableListOf<String>()
        var minLevel = 0
        repeat(240) {
            b.tick(1.0).filterIsInstance<Event.PilotCall>().forEach { calls2 += it.text }
            WeatherSystem.levelAt(b.weather, q.pos)?.let { minLevel = maxOf(minLevel, it.ordinal) }
        }
        assertTrue(calls2.any { "request deviation" in it }, calls2.toString())
        assertTrue(calls2.any { "unable to continue due weather, deviating" in it }, calls2.toString())
        assertTrue(minLevel < WxLevel.HEAVY.ordinal, "flew into ${WxLevel.entries[minLevel]}")
    }

    @Test fun cellOverTheFieldDropsVisibilityAndCeiling() {
        val s = sim()
        assertEquals(9999, s.fieldVisibilityM())
        s.weather += staticCell(Vec(0.0, 0.0), 1.0)
        assertTrue(s.fieldVisibilityM() < 1500 && s.fieldCeilingFt() < 1000)
        val p = plane(s, "V1", Vec(6.0, -6.0), 3000.0, 315.0)
        assertFalse(s.fieldVisible(p))
        assertTrue(s.apply(p, parseCommands("VIS 32L")!!).first.startsWith("Negative, field not in sight"))
    }

    @Test fun windshearGoAroundOnShortFinal() {
        var windshear = 0
        for (seed in 1L..4L) {
            val s = sim(seed)
            val start = r32l.thr + unit(r32l.course + 180).let { Vec(it.x * 6, it.y * 6) }
            val p = plane(s, "WS$seed", start, 70 + 6 * GS_FT_PER_NM, r32l.course, ias = 160.0)
            s.apply(p, parseCommands("ILS 32L")!!)
            s.weather += staticCell(r32l.thr + unit(r32l.course + 180).let { Vec(it.x * 1.5, it.y * 1.5) }, 1.0)
            repeat(300) { if (!p.phase.terminal && p.phase != Phase.GO_AROUND) s.tick(1.0) }
            if (p.phase == Phase.GO_AROUND && p.fsm.goAroundReason == "windshear") windshear++
        }
        assertTrue(windshear >= 3, "windshear go-arounds: $windshear of 4")
    }
}
