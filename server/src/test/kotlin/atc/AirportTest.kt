package atc

import atc.protocol.*
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.*

/** Every airport's data is complete and playable, and a session stays at the airport it was started at. */
class AirportTest {
    private val sin = Airspace.load("WSSS")
    private val bkk = Airspace.load("VTBS")
    private val hkg = Airspace.load("VHHH")

    private fun flows(icao: String) = Airspace.load(icao).let { listOf(it.withFlow(false), it.withFlow(true)) }

    @Test fun everyAirportIsComplete() {
        assertEquals(DEFAULT_AIRPORT, Airspace.airports.first().icao)
        for (a in Airspace.airports) {
            val def = Airspace.load(a.icao).def
            assertEquals(a, AirportInfo(def.icao, def.iata, def.city))
            assertTrue(Airspace.coastline(a.icao).isNotEmpty(), a.icao)
            assertEquals(def.fixes.size, def.fixes.map { it.name }.toSet().size, "${a.icao}: a fix twice")
            for (al in def.airlines) {
                assertTrue(al.types.all { t -> def.types.any { it.code == t } }, "${a.icao} ${al.icao} types")
                assertTrue(al.routes.keys.all { r -> def.airports.any { it.icao == r } }, "${a.icao} ${al.icao} routes")
            }
            for (air in flows(a.icao)) {
                val arrivals = air.runways.filter { it.active }
                assertTrue(arrivals.isNotEmpty() && air.stars.isNotEmpty() && air.sids.isNotEmpty(), a.icao)
                for (r in arrivals) assertNotNull(air.approach(r.id), "${a.icao} ${r.id}")
                for (s in air.stars) {
                    assertTrue(s.entry.entry && s.entry.pos.len() < SECTOR_NM, "${a.icao} ${s.name} entry")
                    assertNotNull(air.approach(s.runway)!!.legsVia(s.legs.last().fix.name), "${a.icao} ${s.name}: no link to ILS ${s.runway}")
                }
                for (r in air.runways.filter { it.departures }) assertTrue(air.sids.any { it.runway == r.id }, "${a.icao} no SID off ${r.id}")
                val g = assertNotNull(air.ground, a.icao)
                for (r in air.runways.filter { it.active || it.departures }) {
                    assertTrue(g.exits(r).isNotEmpty(), "${a.icao} ${r.id} exits") // Domodedovo 13L/31R has them at its ends only
                    val exit = g.exitFor(r, 1.25)!!.first; val hold = g.exits(r).first().first
                    for (st in g.stands) {
                        assertNotNull(g.path(exit, st.node), "${a.icao} ${r.id} to ${st.ref}")
                        assertNotNull(g.path(st.node, hold), "${a.icao} ${st.ref} to ${r.id}")
                    }
                }
            }
        }
    }

    @Test fun airportsSurviveTheTables() {
        val all = AirportData.fromMigrations()
        for (a in all) {
            val rows = AirportTables.rows(a, 1)
            assertEquals(AirportTables.AIRPORTS, rows.keys.last(), "the row that makes a revision count is written last")
            assertEquals(AirportTables.COLUMNS.keys, rows.keys)
            assertEquals(a, AirportTables.read(a.icao) { rows.getValue(it) })
        }
        val files = AirportData.files(all)
        // the picker shows the same order from the files and from the database
        assertEquals(all.map { it.icao }, HistoryJson.decodeFromString(kotlinx.serialization.builtins.ListSerializer(AirportInfo.serializer()), files.getValue("airports/index.json")).map { it.icao })
    }

    @Test fun changiRunwaysAndDirections() {
        assertEquals("02C/02L", sin.flowName(false)); assertEquals("20C/20R", sin.flowName(true))
        val south = sin.withFlow(true)
        assertEquals(setOf("20R", "20C"), south.runways.filter { it.active }.map { it.id }.toSet())
        assertEquals(0.7, south.runways.first { it.id == "20C" }.departureShare)
        for (r in sin.runways) assertTrue(abs(angleDiff(r.course, if (r.id.startsWith("02")) 23.0 else 203.0)) < 0.5, "${r.id} ${r.course}")
        // the third runway is drawn as closed, and nothing uses it
        val closed = GameCore(sin, out = {}).staticMsg().closedRunways.single()
        assertEquals("02R/20L", closed.id)
        assertEquals(2.16, Vec(closed.endX - closed.x, closed.endY - closed.y).len(), 0.02)
        assertTrue(sin.withFlow(true).runways.none { it.id in closed.id.split("/") })
        val sims = (1..40).map { Sim(sin, Random(it), flowFromWind = true) }
        assertTrue(sims.any { it.otherFlow } && sims.any { !it.otherFlow })
        for (s in sims) assertTrue(s.tailwindKt() <= 0.0, "from ${s.windFrom}")
    }

    @Test fun arrivalsLandOffEveryStarAtEveryAirport() {
        // Kuala Lumpur's STARs are flown by SimTest
        val failed = Airspace.airports.filter { it.icao != DEFAULT_AIRPORT }.flatMap { notLandedOffEveryStar(Airspace.load(it.icao)) }
        assertTrue(failed.isEmpty(), failed.joinToString("\n"))
    }

    private fun notLandedOffEveryStar(ap: Airspace): List<String> {
        val failed = mutableListOf<String>()
        for (other in listOf(false, true)) {
            val seed = (1..40).first { Sim(ap, Random(it), flowFromWind = true).otherFlow == other }
            fun sim() = Sim(ap, Random(seed), flowFromWind = true).apply { nextSpawn = 1e9; windKt = 0.0; windDrifts = false; weatherEnabled = false; readbackErrorRate = 0.0; pilotCalls = false }
            for (name in sim().air.stars.map { it.name }) for (type in listOf("A320", "A359")) {
                val sim = sim(); val st = sim.air.stars.first { it.name == name }
                val p = Plane("N1", "x", sim.air.types.getValue(type), st.entry.pos, 15000.0, (st.legs[1].fix.pos - st.entry.pos).bearing(), 280.0, st)
                sim.planes += p; p.viaStar = true
                val phases = mutableListOf(p.phase); var cleared = false
                val trace = mutableListOf<String>()
                repeat(5400) {
                    if (p.phase.terminal) return@repeat
                    if (!cleared && (p.pos - st.legs.last().fix.pos).len() < 15) { sim.apply(p, parseCommands("ILS ${st.runway}")!!); cleared = true }
                    sim.tick(1.0)
                    if (phases.last() != p.phase) phases += p.phase
                    if (p.phase == Phase.ON_GLIDESLOPE) sim.apply(p, parseCommands("HO")!!)
                    if (sim.simTime.toInt() % 20 == 0 && Phase.GO_AROUND !in phases) trace += "%.1f/%.1f %.0fft %.0fkt %.0f %s".fmt(p.pos.x, p.pos.y, p.alt, p.ias, p.hdg, p.phase)
                }
                if (p.phase != Phase.LANDED || p.fsm.rwy?.id != st.runway || Phase.GO_AROUND in phases) failed += "${ap.def.icao} $name ILS ${st.runway} $type: $phases ${p.fsm.goAroundReason}; ${trace.takeLast(30)}"
            }
        }
        return failed
    }

    @Test fun bangkokRunwaysAndDirections() {
        val south = bkk.withFlow(true)
        assertEquals(setOf("01", "02R"), bkk.runways.filter { it.active }.map { it.id }.toSet())
        assertEquals(setOf("19", "20L"), south.runways.filter { it.active }.map { it.id }.toSet())
        // the west runway has no ILS: departures only
        assertEquals(setOf("01", "02L"), bkk.runways.filter { it.departures }.map { it.id }.toSet())
        assertEquals(setOf("19", "20R"), south.runways.filter { it.departures }.map { it.id }.toSet())
        for (r in bkk.runways) assertTrue(abs(angleDiff(r.course, if (r.id.startsWith("0")) 14.4 else 194.4)) < 0.5, "${r.id} ${r.course}")
        for (air in listOf(bkk, south)) for (r in air.runways.filter { it.departures }) assertEquals(20, air.sids.count { it.runway == r.id }, r.id)
    }

    @Test fun hongKongRunwaysAndDirections() {
        val west = hkg.withFlow(true)
        assertEquals("07C/07L/07R", hkg.flowName(false))
        assertEquals(setOf("07L", "07R"), hkg.runways.filter { it.active }.map { it.id }.toSet())
        assertEquals(setOf("25L", "25R"), west.runways.filter { it.active }.map { it.id }.toSet())
        assertEquals(setOf("07C", "07R"), hkg.runways.filter { it.departures }.map { it.id }.toSet())
        assertEquals(setOf("25C", "25L"), west.runways.filter { it.departures }.map { it.id }.toSet())
        for (r in hkg.runways) assertTrue(abs(angleDiff(r.course, if (r.id.startsWith("07")) 70.9 else 250.9)) < 0.5, "${r.id} ${r.course}")
        assertEquals("one one eight decimal two", hkg.towerFreqSpoken("07L"))
        assertEquals(listOf(Cmd.Ils("25R"), Cmd.Handoff), parsePhrase("cleared ILS runway two five right contact Hong Kong tower"))
    }

    @Test fun bangkokOnTheRadio() {
        assertEquals("one one eight decimal two", bkk.towerFreqSpoken("01"))
        assertEquals("one one niner decimal zero", bkk.towerFreqSpoken("20L"))
        assertEquals(listOf(Cmd.Ils("02R"), Cmd.Handoff), parsePhrase("cleared ILS runway zero two right contact Suvarnabhumi tower"))
        val sim = Sim(bkk, Random(1)).apply { pilotCalls = false; nextSpawn = 0.0 }
        val p = generateSequence { sim.spawn() }.first()
        assertTrue(sim.initialCall(p, "Alfa").startsWith("Suvarnabhumi Arrival, "))
    }

    @Test fun changiOnTheRadio() {
        assertEquals("one one eight decimal two five", sin.towerFreqSpoken("02C"))
        assertEquals("one one eight decimal eight", Airspace.load().towerFreqSpoken("32L"))
        assertEquals(listOf<Cmd>(Cmd.Ils("02C")), parsePhrase("cleared ILS approach runway zero two centre"))
        assertEquals(listOf<Cmd>(Cmd.Expect("20C")), parsePhrase("expect ILS approach runway two zero center"))
        assertEquals(listOf(Cmd.Ils("33"), Cmd.Handoff), parsePhrase("cleared ILS runway 33 contact Singapore tower"))
        val sim = Sim(sin, Random(1)).apply { pilotCalls = false; nextSpawn = 0.0 }
        val p = generateSequence { sim.spawn() }.first()
        assertTrue(sim.initialCall(p, "Alfa").startsWith("Singapore Approach, "))
    }

    @Test fun everyTowerCanBeNamed() {
        for (a in Airspace.airports) {
            val tower = Airspace.load(a.icao).def.towerCall
            assertEquals(listOf<Cmd>(Cmd.Handoff), parsePhrase("contact $tower"), tower)
        }
        assertEquals(listOf<Cmd>(Cmd.Handoff), parsePhrase("contact tower"))
        assertEquals(listOf<Cmd>(Cmd.Handoff), parsePhrase("contact Abu Dhabi tower"))
    }

    @Test fun everyRouteReachesTheAirport() {
        // a generated arrival from any origin finds a STAR, Manila (just over 45° from both neighbours) included
        for (base in listOf(sin, bkk)) for (other in listOf(false, true)) for (ap in base.def.airports) {
            val air = base.withFlow(other)
            assertTrue(abs(angleDiff(air.bearingTo(ap.icao)!!, air.starsToward(air.bearingTo(ap.icao)!!).first().entry.pos.bearing())) < 50, "${base.def.icao} ${ap.icao}")
        }
    }

    @Test fun aSessionKeepsItsAirport() {
        val out = mutableListOf<ServerMsg>()
        val g = GameCore(Airspace.load(), out = { out += it })
        g.selectAirport("WSSS")
        val st = out.filterIsInstance<StaticMsg>().last()
        assertEquals("WSSS" to "SIN", st.airport to st.iata)
        assertTrue(st.scenarios.none { it.id == "real_kul_peak" } && st.scenarios.any { it.id == "live" })
        g.selectAirport("XXXX"); assertEquals("WSSS", g.air.def.icao)
        val spec = g.newSpec("quiet", Position.APPROACH, 5, timed = false, Random(2))
        assertEquals("WSSS", spec.airport)
        g.start(spec); repeat(600) { g.step(1.0) }
        g.selectAirport("WMKK"); assertEquals("WSSS", g.air.def.icao, "not while a session is open")
        // rebuilt by a core that was at the other airport
        val b = GameCore(Airspace.load(), out = {}); b.start(spec); repeat(600) { b.step(1.0) }
        assertEquals(g.planeDtos(g.sim!!), b.planeDtos(b.sim!!))
        val meta = SessionMetaDto("id", "b", "quiet", "approach", false, startedAt = 0, airport = "WSSS")
        assertEquals("WSSS", meta.runSpec().airport)
        // recorded before there was a choice
        assertEquals("WMKK", HistoryJson.decodeFromString(RunSpec.serializer(), """{"scenario":"quiet","departure":false,"seed":1,"rngSeed":2,"timed":false}""").airport)
    }

    @Test fun noDescentRequestRightAfterTheFirstCall() {
        for (a in Airspace.airports) for (seed in 1..15) {
            val sim = Sim(Airspace.load(a.icao), Random(seed), Scenario.byId("quiet"), flowFromWind = true).apply { nextSpawn = 1e9; weatherEnabled = false }
            val p = generateSequence { sim.spawn() }.first()
            sim.initialCall(p, "Alfa")
            val at = sim.simTime
            repeat(600) {
                for (e in sim.tick(1.0)) if (e is Event.PilotCall && e.plane === p && "request descent" in e.text)
                    assertTrue(sim.simTime - at >= DESCENT_REQUEST_IDLE_S, "${a.icao} $seed: asked ${sim.simTime - at} s after its first call")
            }
        }
    }
}
