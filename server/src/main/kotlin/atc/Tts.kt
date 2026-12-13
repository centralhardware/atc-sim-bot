package atc

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pilot voices: Piper (VITS) ONNX voices run with onnxruntime; phonemes come from the espeak-ng CLI bundled
 * in the image (same IPA Piper itself uses). Output is a 16-bit mono WAV at half the voice's rate (radio band).
 */
/**
 * Synthesis runs on one low-priority thread of its own, never on the tick, the WebSocket or the shared pools:
 * on a 2-core host a burst of lines must not starve the sim of CPU.
 */
val TtsDispatcher = Executors.newSingleThreadExecutor { r ->
    Thread(r, "tts").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
}.asCoroutineDispatcher()

/** Finished pilot audio by content key, served at /tts/<key>.wav; bounded LRU. */
object AudioStore {
    private val map = object : LinkedHashMap<String, ByteArray>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, ByteArray>) = size > 400
    }
    fun key(text: String, voice: Int): String =
        MessageDigest.getInstance("SHA-256").digest("$voice\u0000$text".toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
    fun put(key: String, b: ByteArray) = synchronized(map) { map[key] = b }
    fun get(key: String): ByteArray? = synchronized(map) { map[key] }
}

interface Speech {
    val voices: List<String>
    suspend fun synth(text: String, voice: Int): ByteArray?
}

class PiperTts(private val dir: File) : Speech {
    @Serializable private data class Espeak(val voice: String)
    @Serializable private data class Audio(val sample_rate: Int)
    @Serializable private data class Config(val audio: Audio, val espeak: Espeak, val phoneme_id_map: Map<String, List<Long>>)

    private val env = OrtEnvironment.getEnvironment()
    private val json = Json { ignoreUnknownKeys = true }
    private val files = dir.listFiles { f -> f.name.endsWith(".onnx") }?.sortedBy { it.name } ?: emptyList()
    override val voices = files.map { it.name.removeSuffix(".onnx") }

    private class Voice(val session: OrtSession, val cfg: Config, val keys: List<String>)
    private val loaded = HashMap<Int, Voice>()

    private fun voice(i: Int): Voice = synchronized(loaded) {
        loaded.getOrPut(i) {
            val f = files[i]
            val cfg = json.decodeFromString<Config>(File(f.path + ".json").readText())
            Voice(env.createSession(f.path, OrtSession.SessionOptions().apply { setIntraOpNumThreads(1) }), cfg,
                cfg.phoneme_id_map.keys.sortedByDescending { it.length })
        }
    }

    fun phonemes(text: String, lang: String): String {
        val p = ProcessBuilder(File(dir, "espeak-ng").path, "--path=${dir.path}", "-q", "--ipa", "-v", lang, text)
            .apply { environment()["LD_LIBRARY_PATH"] = dir.path }.redirectErrorStream(false).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(5, TimeUnit.SECONDS)
        return out.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(", ")
    }

    override suspend fun synth(text: String, voice: Int): ByteArray? = withContext(TtsDispatcher) {
        if (files.isEmpty()) return@withContext null
        val v = voice(Math.floorMod(voice, files.size))
        val ids = phonemeIds(phonemes(text, v.cfg.espeak.voice), v.cfg.phoneme_id_map, v.keys)
        val audio = OnnxTensor.createTensor(env, LongBuffer.wrap(ids), longArrayOf(1, ids.size.toLong())).use { input ->
            OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(ids.size.toLong())), longArrayOf(1)).use { len ->
                // noise, length (pilots talk fast: 0.85), noise width
                OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(0.667f, 0.85f, 0.8f)), longArrayOf(3)).use { scales ->
                    v.session.run(mapOf("input" to input, "input_lengths" to len, "scales" to scales)).use { r ->
                        val t = r[0] as OnnxTensor
                        val fb = t.floatBuffer
                        FloatArray(fb.remaining()).also { fb.get(it) }
                    }
                }
            }
        }
        wav(audio, v.cfg.audio.sample_rate)
    }

    companion object {
        /** Piper's id sequence: BOS, then every phoneme followed by the pad, then EOS; longest match on the map. */
        fun phonemeIds(ph: String, map: Map<String, List<Long>>, keys: List<String> = map.keys.sortedByDescending { it.length }): LongArray {
            val pad = map.getValue("_")[0]
            val out = mutableListOf(map.getValue("^")[0], pad)
            var i = 0
            while (i < ph.length) {
                val k = keys.firstOrNull { ph.startsWith(it, i) }
                if (k == null) { i++; continue }
                out += map.getValue(k)[0]; out += pad; i += k.length
            }
            out += map.getValue("$")[0]
            return out.toLongArray()
        }

        /** Normalised, decimated by 2 (radio band only needs ~3 kHz), 16-bit PCM WAV. */
        fun wav(samples: FloatArray, rate: Int): ByteArray {
            val peak = samples.maxOfOrNull { abs(it) }?.coerceAtLeast(1e-4f) ?: 1f
            val n = samples.size / 2
            val pcm = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until n) pcm.putShort(((samples[2 * i] + samples[2 * i + 1]) / 2 / peak * 0.9f * 32767).roundToInt().toShort())
            val r = rate / 2
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()).putInt(36 + n * 2).put("WAVE".toByteArray()).put("fmt ".toByteArray())
                .putInt(16).putShort(1).putShort(1).putInt(r).putInt(r * 2).putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(n * 2)
            return ByteArrayOutputStream().apply { write(h.array()); write(pcm.array()) }.toByteArray()
        }
    }
}

/** LRU cache by (voice, text) in front of a [Speech]: readbacks repeat a lot. */
class CachedSpeech(private val inner: Speech, private val max: Int = 300) : Speech {
    override val voices get() = inner.voices
    private val cache = object : LinkedHashMap<Pair<Int, String>, ByteArray>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Pair<Int, String>, ByteArray>) = size > max
    }
    var hits = 0; private set

    override suspend fun synth(text: String, voice: Int): ByteArray? {
        val key = voice to text
        synchronized(cache) { cache[key]?.let { hits++; return it } }
        val b = inner.synth(text, voice) ?: return null
        synchronized(cache) { cache[key] = b }
        return b
    }

    companion object {
        /** The image ships the voices in /opt/tts (TTS_DIR); without them there is simply no audio. */
        val shared: Speech by lazy {
            val dir = File(System.getenv("TTS_DIR") ?: "/opt/tts")
            CachedSpeech(PiperTts(dir))
        }
    }
}
