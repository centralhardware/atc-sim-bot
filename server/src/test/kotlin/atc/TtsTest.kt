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
    private class Fake : Speech {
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

    @Test fun pilotLinesGetAnAudioUrlWithTheirId() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val game = Game(Airspace.load(), scope, tickMs = 30, speech = Fake(), rnd = { Random(3) }) { readbackErrorRate = 0.0 }
            game.voiceOn = true
            val msgs = scope.async {
                game.out.map { ProtocolJson.decodeFromString(ServerMsg.serializer(), it) }
                    .filter { it is RadioMsg && it.from == "pilot" || it is AudioMsg }.take(2).toList()
            }
            kotlinx.coroutines.delay(300) // let the collector subscribe
            game.start()
            withTimeout(10_000) {
                val (m, a) = msgs.await().let { it[0] as RadioMsg to it[1] as AudioMsg }
                assertEquals(m.id, a.id)
                val key = a.url.removePrefix("/tts/").removeSuffix(".wav")
                assertTrue(String(AudioStore.get(key)!!).endsWith(m.text))
            }
        } finally { scope.cancel() }
    }

    /** A synthesis that hogs its thread for seconds must not slow the tick or hold back the state frames. */
    @Test fun ticksKeepTheirCadenceWhileSynthesisIsSlow() = runBlocking {
        val started = java.util.concurrent.atomic.AtomicInteger()
        val slow = object : Speech {
            override val voices = listOf("slow")
            override suspend fun synth(text: String, voice: Int): ByteArray { started.incrementAndGet(); Thread.sleep(3000); return byteArrayOf(1) }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val game = Game(Airspace.load(), scope, tickMs = 50, speech = slow, rnd = { Random(3) }) { readbackErrorRate = 0.0 }
            game.voiceOn = true
            val stamps = java.util.concurrent.ConcurrentLinkedQueue<Long>()
            scope.launch { game.out.collect { if (it.contains("\"type\":\"state\"")) stamps += System.nanoTime() } }
            kotlinx.coroutines.delay(300)
            game.start()
            withTimeout(10_000) { while (game.sim?.active().isNullOrEmpty()) kotlinx.coroutines.delay(20) }
            stamps.clear()
            val cs = game.sim!!.active().first().callsign
            repeat(5) { i -> game.command(cs, "H${(i + 1) * 30}") }
            kotlinx.coroutines.delay(3000)
            assertTrue(started.get() >= 1, "synthesis ran")
            val gaps = stamps.toList().zipWithNext { a, b -> (b - a) / 1_000_000 }
            assertTrue(gaps.size >= 30, "state frames ${gaps.size}")
            assertTrue(gaps.max() < 500, "longest gap between state frames ${gaps.max()} ms")
        } finally { scope.cancel() }
    }
}
