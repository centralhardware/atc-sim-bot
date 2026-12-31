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

    /** Flies one arrival down the 32L final; true if it went around for windshear. */
    private fun windshearOnFinal(s: Sim, cs: String): Boolean {
        val start = r32l.thr + unit(r32l.course + 180).let { Vec(it.x * 6, it.y * 6) }
        val p = plane(s, cs, start, 70 + 6 * GS_FT_PER_NM, r32l.course, ias = 160.0)
        s.apply(p, parseCommands("ILS 32L")!!)
        repeat(300) { if (!p.phase.terminal && p.phase != Phase.GO_AROUND) s.tick(1.0) }
        val hit = p.phase == Phase.GO_AROUND && p.fsm.goAroundReason == "windshear"
        s.planes.remove(p)
        return hit
    }

    @Test fun windshearGoAroundIsOccasionalAndNeverTwiceInARow() {
        var first = 0
        for (seed in 1L..40L) {
            val s = sim(seed)
            // an extreme cell parked on the short final
            s.weather += staticCell(r32l.thr + unit(r32l.course + 180).let { Vec(it.x * 1.5, it.y * 1.5) }, 1.0)
            if (!windshearOnFinal(s, "WS$seed")) continue
            first++
            assertFalse(windshearOnFinal(s, "WT$seed"), "seed $seed: two windshear go-arounds in a row")
        }
        assertTrue(first in 1..18, "windshear go-arounds: $first of 40")
    }

    /** Ticks [s] for [n] seconds; fails if [p] asks for, or starts, a weather deviation. */
    private fun assertNeverDeviates(s: Sim, p: Plane, n: Int, what: String) = repeat(n) {
        if (p.phase.terminal) return@repeat
        val calls = s.tick(1.0).filterIsInstance<Event.PilotCall>().map { it.text }
        assertNotEquals(Phase.DEVIATING, p.phase, "$what: deviated at ${p.alt} ft, ${p.pos}")
        assertTrue(calls.none { "deviating" in it || "request deviation" in it }, "$what: $calls")
    }

    /** On the 32L glide path [nm] from the threshold, an extreme cell [ahead] NM in front of it. */
    private fun onGlidePathWithCellAhead(s: Sim, nm: Double, ahead: Double): Plane {
        val u = unit(r32l.course)
        val p = plane(s, "GP1", r32l.thr + Vec(-u.x * nm, -u.y * nm), r32l.elevationFt + nm * GS_FT_PER_NM, r32l.course, ias = 150.0)
        s.apply(p, parseCommands("ILS 32L")!!)
        repeat(5) { s.tick(1.0) }
        assertEquals(Phase.ON_GLIDESLOPE, p.phase)
        s.weather += staticCell(p.pos + Vec(u.x * ahead, u.y * ahead), 1.0)
        assertNotNull(s.weatherAhead(p, 1.5))
        return p
    }

    @Test fun noWeatherDeviationOnTheGlideslope() {
        val s = sim()
        assertNeverDeviates(s, onGlidePathWithCellAhead(s, 8.0, 5.0), 300, "on the glideslope")
    }

    @Test fun noWeatherDeviationJustAfterAGoAround() {
        // GIA877, 2026-12-31: windshear go-around at 2.9 NM, "direct SALRU" 14 s later, and it turned 40 degrees off the
        // final at 1500 ft the next second
        for (next in listOf("direct", "vector")) {
            val s = sim()
            val p = onGlidePathWithCellAhead(s, 4.0, 5.0)
            s.apply(p, listOf(Cmd.GoAround))
            assertEquals(Phase.GO_AROUND, p.phase)
            assertNeverDeviates(s, p, 14, "going around")
            if (next == "direct") p.fsm.process(DirectEvent(air.stars.first().legs.first().fix))
            else s.apply(p, listOf(Cmd.Heading(r32l.course.toInt(), null)))
            assertEquals(if (next == "direct") Phase.DIRECT else Phase.VECTORED, p.phase)
            assertNotNull(s.weatherAhead(p, 1.5))
            assertNeverDeviates(s, p, 120, "$next after a go-around")
        }
    }

    @Test fun clearedOnTheStarWeatherIsAvoidedFarOutButNotNearTheRunway() {
        // (cleared for the approach, NM from the threshold) -> turns away
        for ((cleared, nm, deviates) in listOf(Triple(false, 12.0, true), Triple(true, 40.0, true), Triple(true, 12.0, false))) {
            val s = sim()
            val hdg = r32l.course
            // abeam the threshold, flying parallel to the runway
            val side = unit(hdg + 90)
            val p = Plane("ST1", "x", air.types.getValue("A320"), r32l.thr + Vec(side.x * nm, side.y * nm), 9000.0, hdg, 250.0, air.stars.first())
            s.planes += p
            s.tick(1.0) // a new plane has no ground speed before its first tick
            val u = unit(p.hdg)
            s.weather += staticCell(p.pos + Vec(u.x * 7, u.y * 7), 1.0)
            if (cleared) p.fsm.process(IlsEvent(r32l))
            assertEquals(Phase.ON_STAR, p.phase)
            assertNotNull(s.weatherAhead(p, 1.5))
            if (deviates) { s.tick(1.0); assertEquals(Phase.DEVIATING, p.phase, "cleared $cleared, $nm NM") }
            else assertNeverDeviates(s, p, 30, "cleared, $nm NM from the runway")
        }
    }

    // ---- wind and ATIS ----

    @Test fun atisChangesOnSignificantWindAndCrewsReportIt() {
        val s = sim().apply { windFrom = 300.0; windKt = 8.0 }
        val p = plane(s, "AT1", Vec(0.0, -30.0), 9000.0, 360.0)
        p.fsm.process(InitialCallEvent)
        repeat(5) { s.tick(1.0) }
        val first = s.atis
        assertTrue(s.systemNotes.isEmpty())
        // small drift: same letter
        s.windFrom = 310.0; s.windKt = 12.0
        repeat(5) { s.tick(1.0) }
        assertEquals(first, s.atis)
        // a 40° shift at 12 kt: new letter, announced, and the crew reports it within two minutes
        s.windFrom = 350.0
        val calls = mutableListOf<String>()
        repeat(150) { s.tick(1.0).filterIsInstance<Event.PilotCall>().forEach { calls += it.text } }
        assertNotEquals(first, s.atis)
        assertTrue(s.systemNotes.any { it.startsWith("ATIS information ${s.atis} now current: wind 350 degrees 12 knots") }, s.systemNotes.toString())
        assertTrue(calls.any { it.endsWith("we have information ${s.atis}") }, calls.toString())
        // a cell over the field: visibility band changes, another letter
        val before = s.atis
        s.weather += staticCell(Vec(0.0, 0.0), 1.0)
        s.tick(1.0)
        assertNotEquals(before, s.atis)
        assertTrue(s.atisText().contains("thunderstorm in the vicinity"))
    }

    @Test fun gustsAndTailwindNote() {
        val s = sim().apply { windFrom = 300.0; windKt = 8.0 }
        s.tick(1.0)
        assertNull(s.windGustKt)
        // a strong cell near the field: outflow gusts
        s.weather += staticCell(Vec(6.0, 0.0), 1.0)
        s.tick(1.0)
        assertTrue((s.windGustKt ?: 0.0) >= 18, "gust ${s.windGustKt}")
        // wind from behind the 32s: a tailwind note, once
        val t = sim().apply { windFrom = 150.0; windKt = 14.0 }
        repeat(3) { t.tick(1.0) }
        assertTrue(t.tailwindKt() > 10)
        assertEquals(1, t.systemNotes.count { it.startsWith("Tailwind") }, t.systemNotes.toString())
    }

    @Test fun windShiftsOverASession() {
        val s = Sim(air, Random(3)).apply { nextSpawn = 1e9; weatherEnabled = false; pilotCalls = false; windFrom = 300.0 }
        val dirs = mutableListOf<Double>()
        repeat(4 * 3600) { s.tick(1.0); if (it % 60 == 0) dirs += s.windFrom }
        val spread = dirs.maxOf { d -> dirs.maxOf { kotlin.math.abs(angleDiff(d, it)) } }
        assertTrue(spread >= 20, "wind spread $spread over 4 h")
    }

    // ---- live: METAR ----

    @Test fun parsesMetarWeatherGroups() {
        val m = Metar.fromRaw(240.0, 12.0, 1008, "METAR WMKK 140900Z 24012G25KT 200V280 3000 +TSRA FEW015CB BKN018 OVC090 24/23 Q1008 TEMPO 1500 TSRA")
        assertEquals(25.0, m.gustKt); assertEquals(3000, m.visM); assertEquals(1800, m.ceilingFt)
        assertTrue(m.thunder); assertTrue(m.vicinity)
        val calm = Metar.fromRaw(null, 3.0, 1010, "METAR WMKK 140600Z VRB03KT 9999 FEW020 32/24 Q1010 NOSIG")
        assertNull(calm.gustKt); assertEquals(9999, calm.visM); assertNull(calm.ceilingFt); assertFalse(calm.thunder); assertFalse(calm.vicinity)
        val vc = Metar.fromRaw(300.0, 8.0, 1009, "METAR WMKK 141000Z 30008KT 9000 VCTS SCT020TCU 30/24 Q1009")
        assertFalse(vc.thunder); assertTrue(vc.vicinity)
    }

    @Test fun liveMetarSeedsAndRefreshes() {
        val s = Sim(air, Random(4)).apply { nextSpawn = 1e9; pilotCalls = false }
        s.applyMetar(Metar.fromRaw(240.0, 12.0, 1008, "METAR WMKK 140900Z 24012G25KT 3000 TSRA FEW015CB BKN018 Q1008"))
        assertTrue(s.weather.count { it.centre.len() < 8 } >= 2, "TS at the field seeds cells there")
        assertEquals(1008, s.qnh)
        s.tick(1.0)
        assertTrue((s.windGustKt ?: 0.0) >= 25)
        assertTrue(s.fieldVisibilityM() <= 3000 && s.fieldCeilingFt() <= 1800)
        // a new METAR is applied too, and announced
        s.applyMetar(Metar.fromRaw(200.0, 6.0, 1009, "METAR WMKK 141000Z 20006KT 9999 SCT020 Q1009"))
        assertEquals(1009, s.qnh); assertEquals(200.0, s.windFrom)
        assertTrue(s.systemNotes.any { it.startsWith("New METAR") })
    }
}
