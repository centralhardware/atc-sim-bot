package atc.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class VoiceTest {
    @Test fun stableAndInRange() {
        assertEquals(pilotVoice("MAS123"), pilotVoice("mas123"))
        val all = listOf("MAS123", "AXM2376", "SIA52", "THA350", "QTR844", "CPA721").map(::pilotVoice)
        for (v in all) { assertTrue(v.pitch in 0.9..1.15); assertTrue(v.rate in 1.05..1.2); assertTrue(v.voiceSeed >= 0) }
        assertTrue(all.map { it.voiceSeed }.toSet().size > 3)
        assertNotEquals(pilotVoice("MAS123"), pilotVoice("MAS124"))
    }
}
