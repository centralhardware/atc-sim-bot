package atc

import kotlinx.serialization.Serializable
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/** Weather radar intensity levels, as drawn on the scope. */
enum class WxLevel(val threshold: Double) {
    LIGHT(0.12), MODERATE(0.35), HEAVY(0.6), EXTREME(0.85);
}

/** Lifecycle stage of a convective cell, by the fraction of its life gone. */
enum class CellStage { INITIATION, GROWTH, MATURE, DECAY }

/**
 * A convective cell: [centre] drifts with the steering wind plus its own [drift] deviation. Its core intensity
 * (0..1) follows the lifecycle: initiation → growth → mature → decay over [life] seconds; the field falls off from
 * the core to zero at [radius] × the per-direction [shape] factor. A cell built with no [life] is static (tests, fixed
 * cells): mature at [peak] for ever.
 */
class WeatherCell(
    var centre: Vec,
    var radius: Double,
    val shape: List<Double>,
    var peak: Double = 1.0,
    val life: Double = Double.POSITIVE_INFINITY,
    var age: Double = 0.0,
    var drift: Vec = Vec(0.0, 0.0),
) {
    val static get() = life == Double.POSITIVE_INFINITY
    val stage: CellStage get() {
        if (static) return CellStage.MATURE
        val f = age / life
        return when { f < 0.15 -> CellStage.INITIATION; f < 0.4 -> CellStage.GROWTH; f < 0.7 -> CellStage.MATURE; else -> CellStage.DECAY }
    }
    val dead get() = age >= life

    /** Core intensity now: rises through initiation and growth, holds when mature, falls away in decay. */
    val intensity: Double get() {
        if (static) return peak
        val f = (age / life).coerceIn(0.0, 1.0)
        val k = when {
            f < 0.15 -> 0.3 * f / 0.15
            f < 0.4 -> 0.3 + 0.7 * (f - 0.15) / 0.25
            f < 0.7 -> 1.0
            else -> 1.0 - (f - 0.7) / 0.3
        }
        return peak * k
    }

    /** Extent now: small while it initiates, full size when mature, the anvil spreading a little as it decays. */
    val extent: Double get() {
        if (static) return radius
        val f = (age / life).coerceIn(0.0, 1.0)
        return radius * when { f < 0.4 -> 0.35 + 0.65 * f / 0.4; f < 0.7 -> 1.0; else -> 1.0 + 0.2 * (f - 0.7) / 0.3 }
    }

    private fun shapeAt(bearing: Double): Double {
        val n = shape.size
        val x = norm360(bearing) / 360.0 * n
        val i = x.toInt() % n
        val t = x - x.toInt()
        return shape[i] * (1 - t) + shape[(i + 1) % n] * t
    }

    /** Field intensity at [p]: the core value falling off quadratically to the cell's edge. */
    fun valueAt(p: Vec): Double {
        val d = p - centre
        val r = d.len()
        val edge = extent * shapeAt(d.bearing())
        if (r >= edge) return 0.0
        val q = r / edge
        return intensity * (1 - q * q)
    }

    /** Radius (along the mean shape) inside which the field is at least [level]; 0 if the core doesn't reach it. */
    fun radiusOf(level: WxLevel): Double {
        val i = intensity
        return if (i <= level.threshold) 0.0 else extent * sqrt(1 - level.threshold / i)
    }

    /** Contour polygon of [level], or null if the cell doesn't reach it. */
    fun contour(level: WxLevel): List<Vec>? {
        val i = intensity
        if (i <= level.threshold) return null
        val k = sqrt(1 - level.threshold / i)
        return shape.mapIndexed { j, s ->
            val u = unit(j * 360.0 / shape.size); Vec(centre.x + u.x * extent * s * k, centre.y + u.y * extent * s * k)
        }
    }

    /** The outermost (light) contour: the cell as a single outline. */
    fun polygon(): List<Vec> = contour(WxLevel.LIGHT) ?: emptyList()
}

/** One phase of a scenario's weather: from [atMin] on, [kind] with [cells] cells (or cells per hour for airmass). */
@Serializable
data class WxPhase(
    val atMin: Double,
    /** none: no new cells (existing ones live out their lives); scattered: cells across the sector, drifting in from
     *  upwind; airmass: afternoon convection popping up within 30 NM of the field; squall: a line of cells upwind, once. */
    val kind: String,
    val cells: Int = 0,
    /** Peak intensity scale (0..1]: 1 lets cells reach extreme. */
    val intensity: Double = 1.0,
) {
    init { require(kind in setOf("none", "scattered", "airmass", "squall")) { "weather kind $kind" } }
}

/**
 * The session's convective weather: a scenario pattern of phases, each initiating cells that live through their
 * lifecycle, drift with the steering wind, split and merge. Deterministic for its [rnd]; cheap (a dozen cells,
 * O(n²) merge check once a tick).
 */
class WeatherSystem(private val rnd: Random, private val pattern: List<WxPhase>, private val sectorNm: Double) {
    val cells = mutableListOf<WeatherCell>()
    private var phaseIdx = -1
    private var nextInit = 0.0
    var time = 0.0; private set
    /** Counters, for tests and the summary. */
    var splits = 0; private set
    var merges = 0; private set
    var initiated = 0; private set

    val phase: WxPhase? get() = pattern.getOrNull(phaseIdx)

    /** Advance by [dt] s; [windFrom]/[windKt] steer the cells. */
    fun tick(dt: Double, windFrom: Double, windKt: Double) {
        time += dt
        while (phaseIdx + 1 < pattern.size && time >= pattern[phaseIdx + 1].atMin * 60) {
            phaseIdx++
            enter(pattern[phaseIdx], windFrom)
        }
        val ph = phase
        // steering: ~70 % of the low-level wind, never quite calm; a squall line moves at 25 kt or more
        val steerKt = max(windKt * 0.7, 6.0).let { if (ph?.kind == "squall") max(it, 25.0) else it }
        val steer = unit(windFrom + 180).let { Vec(it.x * steerKt / 3600, it.y * steerKt / 3600) }
        for (c in cells) {
            if (!c.static) c.age += dt
            c.centre = Vec(c.centre.x + (steer.x + c.drift.x) * dt, c.centre.y + (steer.y + c.drift.y) * dt)
        }
        cells.removeAll { it.dead || it.centre.len() > sectorNm + 30 }
        splitAndMerge(dt)
        if (ph != null && (ph.kind == "scattered" || ph.kind == "airmass") && time >= nextInit) {
            if (cells.count { !it.static && it.stage != CellStage.DECAY } < ph.cells) {
                cells += if (ph.kind == "airmass") airmassCell(ph) else scatteredCell(ph, windFrom, stage0 = false)
                initiated++
            }
            // a new cell every few minutes at most, so they don't all pop up at once
            nextInit = time + rnd.nextDouble(120.0, 360.0)
        }
    }

    private fun enter(ph: WxPhase, windFrom: Double) {
        when (ph.kind) {
            // the first scattered phase starts with cells already at various stages
            "scattered" -> if (cells.none { !it.static }) repeat(ph.cells) { cells += scatteredCell(ph, windFrom, stage0 = true); initiated++ }
            "squall" -> {
                val up = unit(windFrom); val across = unit(windFrom + 90)
                val d = sectorNm * 0.6
                for (i in 0 until ph.cells) {
                    val o = (i - (ph.cells - 1) / 2.0) * 9.0 + rnd.nextDouble(-1.5, 1.5)
                    cells += newCell(Vec(up.x * d + across.x * o, up.y * d + across.y * o), ph, rnd.nextDouble(4.5, 6.5),
                        life = rnd.nextDouble(3000.0, 3600.0), age = rnd.nextDouble(500.0, 900.0))
                    initiated++
                }
            }
        }
        nextInit = time
    }

    private fun newCell(at: Vec, ph: WxPhase, radius: Double, life: Double = rnd.nextDouble(1800.0, 3600.0), age: Double = 0.0) =
        WeatherCell(at, radius, List(10) { 0.7 + rnd.nextDouble() * 0.5 }, peak = ph.intensity * rnd.nextDouble(0.55, 1.0),
            life = life, age = age, drift = Vec(rnd.nextDouble(-2.0, 2.0) / 3600, rnd.nextDouble(-2.0, 2.0) / 3600))

    /** Upwind, 15–45 NM out, so it drifts across the sector; at the start some are already grown. */
    private fun scatteredCell(ph: WxPhase, windFrom: Double, stage0: Boolean): WeatherCell {
        val u = unit(norm360(windFrom + rnd.nextDouble(-60.0, 60.0)))
        val d = rnd.nextDouble(15.0, 45.0)
        val life = rnd.nextDouble(1800.0, 3600.0)
        return newCell(Vec(u.x * d, u.y * d), ph, rnd.nextDouble(4.0, 7.0), life, if (stage0) rnd.nextDouble(0.0, 0.6) * life else 0.0)
    }

    /** Daytime heating: cells initiate anywhere within 30 NM of the airport. */
    private fun airmassCell(ph: WxPhase): WeatherCell {
        val u = unit(rnd.nextDouble(0.0, 360.0))
        val d = rnd.nextDouble(0.0, 30.0)
        return newCell(Vec(u.x * d, u.y * d), ph, rnd.nextDouble(3.5, 6.5))
    }

    /**
     * Real thunderstorms reported (METAR): make sure [count] active cells are there, over the field ([near]) or
     * 10-25 NM out, already grown; existing ones count.
     */
    fun seedConvection(near: Boolean, count: Int) {
        val have = cells.count { !it.static && it.stage != CellStage.DECAY && it.centre.len() < (if (near) 8.0 else 30.0) }
        repeat((count - have).coerceAtLeast(0)) {
            val u = unit(rnd.nextDouble(0.0, 360.0))
            val d = if (near) rnd.nextDouble(0.0, 6.0) else rnd.nextDouble(10.0, 25.0)
            val life = rnd.nextDouble(2400.0, 3600.0)
            cells += newCell(Vec(u.x * d, u.y * d), WxPhase(0.0, "airmass"), rnd.nextDouble(4.0, 6.5), life, age = life * rnd.nextDouble(0.35, 0.5))
            initiated++
        }
    }

    private fun splitAndMerge(dt: Double) {
        // merge: two cells whose cores overlap become one, larger and as strong as the stronger
        var i = 0
        while (i < cells.size) {
            val a = cells[i]
            val j = cells.indices.firstOrNull { k -> k > i && !cells[k].static && !a.static &&
                (cells[k].centre - a.centre).len() < 0.45 * (a.extent + cells[k].extent) }
            if (j != null) {
                val b = cells[j]
                val wa = a.extent * a.extent; val wb = b.extent * b.extent
                a.centre = Vec((a.centre.x * wa + b.centre.x * wb) / (wa + wb), (a.centre.y * wa + b.centre.y * wb) / (wa + wb))
                a.radius = min(sqrt(a.radius * a.radius + b.radius * b.radius), 10.0)
                a.peak = max(a.peak, b.peak)
                cells.removeAt(j); merges++
                continue
            }
            i++
        }
        // split: a big mature cell sometimes divides into two (~once per cell-hour)
        val add = mutableListOf<WeatherCell>()
        for (c in cells) {
            if (c.static || c.stage != CellStage.MATURE || c.radius < 5.0 || rnd.nextDouble() >= dt / 3600.0) continue
            val side = unit(rnd.nextDouble(0.0, 360.0))
            val off = c.radius * 0.6
            c.radius *= 0.75
            c.centre = Vec(c.centre.x - side.x * off / 2, c.centre.y - side.y * off / 2)
            add += WeatherCell(Vec(c.centre.x + side.x * off, c.centre.y + side.y * off), c.radius, c.shape.reversed(),
                peak = c.peak * rnd.nextDouble(0.8, 1.0), life = c.life, age = c.age,
                drift = Vec(c.drift.x + side.x * 3 / 3600, c.drift.y + side.y * 3 / 3600))
            splits++
        }
        cells += add
    }

    companion object {
        /** The pattern implied by the old fields: a squall line, or a steady number of scattered cells. */
        fun legacy(cells: Int, line: Boolean): List<WxPhase> = when {
            cells == 0 -> emptyList()
            line -> listOf(WxPhase(0.0, "squall", cells))
            else -> listOf(WxPhase(0.0, "scattered", cells))
        }

        /** Strongest level at [p] over all cells (null = clear). */
        fun levelAt(cells: List<WeatherCell>, p: Vec): WxLevel? {
            val v = cells.maxOfOrNull { it.valueAt(p) } ?: 0.0
            return WxLevel.entries.lastOrNull { v > it.threshold }
        }
    }
}
