package atc

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class NluTest {
    private val def = Json { ignoreUnknownKeys = true }.decodeFromString<AirspaceDef>(
        NluTest::class.java.getResource("/airspace.json")!!.readText())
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
        assertEquals(listOf(Cmd.ResumeStar), cmds("resume GUPTA one golf arrival").cmds)
    }

    @Test fun parseLineFallsBackToModel() {
        val air = Airspace(def)
        assertEquals(listOf(Cmd.Heading(270, 'L'), Cmd.Altitude(5000)), parseLine("left 270 down 5k", air))
        assertEquals(null, parseLine("roger", air))
    }

    @Test fun nonsenseIsSayAgain() {
        assertIs<NluResult.SayAgain>(nlu.parse("roger"))
        assertIs<NluResult.SayAgain>(nlu.parse("what is the weather like"))
    }

    @Test fun normalizer() {
        assertEquals(5500, Normalize.altitude(listOf("fife", "thousand", "fife", "hundred", "feet")))
        assertEquals(5000, Normalize.altitude(listOf("a50")))
        assertEquals(3000, Normalize.altitude(listOf("3000", "ft")))
        assertEquals(270 to 'L', Normalize.heading(listOf("l270")))
        assertEquals("VKL", Normalize.fix(listOf("victor", "kilo", "lima"), def))
        assertEquals("32R", Normalize.runway(listOf("ils32r"), def))
        assertEquals("KK801", Normalize.fix(listOf("kilo", "kilo", "eight", "zero", "one"), def))
        assertEquals("KK801", Normalize.fix(listOf("kk", "801"), def))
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
