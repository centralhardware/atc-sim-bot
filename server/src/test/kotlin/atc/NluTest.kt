package atc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class NluTest {
    private val air = Airspace.load()
    private val def = air.def
    private val nlu = Nlu(def)

    private fun cmds(text: String): NluResult.Commands {
        val r = nlu.parse(text)
        assertIs<NluResult.Commands>(r, "$text → $r")
        return r
    }

    @Test fun fullPhraseology() {
        val r = cmds("Malaysian one two tree, turn left heading two seven zero, descend and maintain five thousand feet")
        assertEquals("MAS123", r.callsign)
        assertEquals(listOf(Cmd.Heading(270, 'L'), Cmd.Altitude(5000)), r.cmds)
    }

    @Test fun sloppy() {
        assertEquals(listOf(Cmd.Heading(270, 'L'), Cmd.Altitude(5000)), cmds("left 270 down 5k").cmds)
        assertEquals(listOf(Cmd.Speed(210)), cmds("reduce speed 210 knots").cmds)
    }

    @Test fun flightLevelAndFix() {
        assertEquals(listOf(Cmd.Altitude(12000)), cmds("climb flight level one two zero").cmds)
        assertEquals(listOf(Cmd.Direct("GUPTA")), cmds("proceed direct gupta").cmds)
        assertEquals(listOf(Cmd.Direct("NIREN")), cmds("direct nirem").cmds) // typo snaps to the nearest fix
    }

    @Test fun ilsGoAroundHandoff() {
        assertEquals(listOf(Cmd.Ils("32L")), cmds("cleared ILS approach runway three two left").cmds)
        assertEquals(listOf(Cmd.GoAround), cmds("go around").cmds)
        assertEquals(listOf(Cmd.Handoff), cmds("contact tower one one eight decimal eight").cmds)
    }

    @Test fun resumeStar() {
        assertEquals(listOf(Cmd.ResumeStar), cmds("resume own navigation").cmds)
        assertEquals(listOf(Cmd.ResumeStar), cmds("resume GUPTA tree juliett arrival").cmds)
    }

    @Test fun parseLineFallsBackToModel() {
        assertEquals(listOf(Cmd.Heading(270, 'L'), Cmd.Altitude(5000)), parseLine("left 270 down 5k", air))
        assertEquals(listOf(Cmd.Ack(AckKind.ROGER)), parseLine("roger", air)) // roger is a command now
    }

    @Test fun nonsenseIsSayAgain() {
        assertIs<NluResult.SayAgain>(nlu.parse("roger"))
        assertIs<NluResult.SayAgain>(nlu.parse("what is the weather like"))
    }

    @Test fun verbTyposAndBareLevels() {
        val r = cmds("Red Cap two tree seven six, decent 200")
        assertEquals(listOf(Cmd.Altitude(20000)), r.cmds)
        assertEquals(listOf(Cmd.Altitude(12000)), cmds("desend 120").cmds)
        assertEquals(listOf(Cmd.Altitude(24000)), cmds("clb 240").cmds)
        assertEquals(listOf(Cmd.Altitude(5000)), cmds("dscend 5000").cmds)
        assertEquals(listOf(Cmd.Altitude(5000)), cmds("decent five thousand").cmds)
        assertEquals(listOf(Cmd.Heading(300, 'R')), cmds("rite heading 300").cmds)
    }

    @Test fun reports() {
        val r = cmds("Thai tree fife zero, report height")
        assertEquals("THA350", r.callsign)
        assertEquals(listOf(Cmd.Report(ReportKind.LEVEL)), r.cmds)
        assertEquals(listOf(Cmd.Report(ReportKind.HEADING)), cmds("say heading").cmds)
        assertEquals(listOf(Cmd.Report(ReportKind.SPEED)), cmds("confirm your speed").cmds)
        assertEquals(listOf(Cmd.Report(ReportKind.POSITION)), cmds("report position").cmds)
        assertEquals(listOf(Cmd.Report(ReportKind.INTENTIONS)), cmds("say intentions").cmds)
        assertEquals(listOf(Cmd.Report(ReportKind.ESTABLISHED)), cmds("report established").cmds)
        assertEquals(listOf(Cmd.Report(ReportKind.STAR)), cmds("confirm STAR").cmds)
    }

    @Test fun approachClearances() {
        assertEquals(listOf(Cmd.Expect("32L")), cmds("expect ILS approach runway 32L").cmds)
        assertEquals(listOf(Cmd.Expect("32R")), cmds("expect runway three two right").cmds)
        assertEquals(listOf(Cmd.Ils("32R", "MOTKA")), cmds("cleared ILS 32R via MOTKA").cmds)
        assertEquals(listOf(Cmd.Ils("32L", "BEGIN")), cmds("cleared ils approach runway 32L via begin").cmds)
    }

    @Test fun deviation() {
        assertEquals(listOf(Cmd.Deviation(true)), cmds("deviation approved").cmds)
        assertEquals(listOf(Cmd.Deviation(true, 20, 'L')), cmds("deviation approved up to 20 degrees left").cmds)
        assertEquals(listOf(Cmd.Deviation(true, 15, 'R')), cmds("dev ok 15 deg right").cmds)
        assertEquals(listOf(Cmd.Deviation(false)), cmds("unable deviation due traffic").cmds)
    }

    @Test fun chainedDirectHoldExpedite() {
        assertEquals(listOf(Cmd.Direct("MOTKA", listOf("KK957"))), cmds("proceed direct MOTKA then KK957").cmds)
        assertEquals(listOf(Cmd.Direct("KARBO", listOf("PAPGO"))), cmds("direct karbo then papgo").cmds)
        assertEquals(listOf(Cmd.Hold("KARBO")), cmds("hold at KARBO").cmds)
        assertEquals(listOf(Cmd.Hold("EGURI")), cmds("hold over eguri as published").cmds)
        assertEquals(listOf(Cmd.Expedite()), cmds("expedite descent through FL100").cmds)
        assertEquals(listOf(Cmd.Expedite(3000)), cmds("expedite climb at 3000 feet per minute").cmds)
    }

    @Test fun orbits() {
        assertEquals(listOf(Cmd.Orbit('L', 1)), cmds("make one orbit left").cmds)
        assertEquals(listOf(Cmd.Orbit('R', 2)), cmds("make two orbits right for spacing").cmds)
        assertEquals(listOf(Cmd.Orbit('R', null)), cmds("orbit right continue orbiting until advised").cmds)
        assertEquals(listOf(Cmd.Orbit('L', 1)), parseLine("orb l", air)) // strict grammar; the model alone is unsure on two letters
        assertEquals(listOf(Cmd.Orbit('R', 2)), parseLine("orb r2", air))
    }

    @Test fun normalizer() {
        assertEquals(5500, Normalize.altitude(listOf("fife", "thousand", "fife", "hundred", "feet")))
        assertEquals(5000, Normalize.altitude(listOf("a50")))
        assertEquals(3000, Normalize.altitude(listOf("3000", "ft")))
        assertEquals(270 to 'L', Normalize.heading(listOf("l270")))
        assertEquals("VKL", Normalize.fix(listOf("victor", "kilo", "lima"), def))
        assertEquals("32R", Normalize.runway(listOf("ils32r"), def))
        assertEquals("KK846", Normalize.fix(listOf("kilo", "kilo", "eight", "four", "six"), def))
        assertEquals("KK846", Normalize.fix(listOf("kk", "846"), def))
        assertEquals("THA88", Normalize.callsign(listOf("thai", "88"), def))
    }

    @Test fun fast() {
        nlu.parse("warm up")
        val t = System.nanoTime()
        repeat(100) { nlu.parse("Malaysian one two tree turn left heading two seven zero descend five thousand") }
        val ms = (System.nanoTime() - t) / 1e6 / 100
        println("NLU latency %.2f ms".format(ms))
        assertTrue(ms < 50)
    }
}
