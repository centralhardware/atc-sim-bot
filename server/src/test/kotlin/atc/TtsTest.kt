package atc

import atc.protocol.AudioMsg
import atc.protocol.ProtocolJson
import atc.protocol.RadioMsg
import atc.protocol.ServerMsg
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TtsTest {
    internal class Fake : Speech {
        var calls = 0
        override val voices = listOf("a", "b")
        override suspend fun synth(text: String, voice: Int): ByteArray { calls++; return "$voice:$text".encodeToByteArray() }
    }

    @Test fun phonemeIdsLongestMatchWithPads() {
        val map = mapOf("^" to listOf(1L), "_" to listOf(0L), "$" to listOf(2L), "a" to listOf(5L), "ɪ" to listOf(6L), "aɪ" to listOf(7L), " " to listOf(3L))
        // "aɪ" is one phoneme, unknown characters are skipped
        assertContentEquals(longArrayOf(1, 0, 7, 0, 3, 0, 5, 0, 2), PiperTts.phonemeIds("aɪ ?a", map))
    }

    @Test fun wavHeaderHalvesTheRate() {
        val w = PiperTts.wav(FloatArray(2000) { if (it % 2 == 0) 0.5f else -0.5f }, 22050)
        val b = ByteBuffer.wrap(w).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(w, 0, 4)); assertEquals("WAVE", String(w, 8, 4))
        assertEquals(11025, b.getInt(24)); assertEquals(44 + 1000 * 2, w.size)
    }

    @Test fun cacheByVoiceAndText() = runBlocking {
        val f = Fake(); val c = CachedSpeech(f, max = 2)
        c.synth("hello", 0); c.synth("hello", 0); c.synth("hello", 1)
        assertEquals(2, f.calls); assertEquals(1, c.hits)
        c.synth("x", 0); c.synth("hello", 0) // evicted (LRU of 2): synthesized again
        assertEquals(4, f.calls)
    }
}
