package atc

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The plain-Kotlin forward pass (what the browser runs) against ONNX Runtime on the trained model.onnx: same logits.
 * Fails too when weights.json was not regenerated after a retrain (tools/nlu_weights.py).
 */
class NluParityTest {
    @Test fun kotlinForwardPassMatchesOnnxRuntime() {
        val model = NluModel(resourceText("nlu/weights.json")!!)
        val env = OrtEnvironment.getEnvironment()
        val session = env.createSession(NluParityTest::class.java.getResourceAsStream("/nlu/model.onnx")!!.readBytes())
        val chars = "abcdefghijklmnopqrstuvwxyz0123456789"; val maxC = 12
        val lines = File("../ml/handwritten.tsv").readLines().filter { !it.startsWith("#") && it.isNotBlank() }.map { it.substringBefore('\t') } +
            listOf("x", "left 270 down 5k", "orb r2", "supercalifragilisticexpialidocious 999999999999999")
        var worst = 0f
        for (line in lines) {
            val toks = Nlu.tokenize(line).ifEmpty { continue }
            val ids = Array(toks.size) { w -> IntArray(maxC) { i -> toks[w].getOrNull(i)?.let { c -> chars.indexOf(c).let { if (it < 0) 1 else it + 2 } } ?: 0 } }
            val (tags, ints) = model.run(ids)
            val flat = LongArray(toks.size * maxC) { ids[it / maxC][it % maxC].toLong() }
            OnnxTensor.createTensor(env, LongBuffer.wrap(flat), longArrayOf(1, toks.size.toLong(), maxC.toLong())).use { c ->
                OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(toks.size) { 1f }), longArrayOf(1, toks.size.toLong())).use { m ->
                    session.run(mapOf("chars" to c, "mask" to m)).use { out ->
                        @Suppress("UNCHECKED_CAST") val t = (out[0].value as Array<Array<FloatArray>>)[0]
                        @Suppress("UNCHECKED_CAST") val i = (out[1].value as Array<FloatArray>)[0]
                        for (w in t.indices) for (k in t[w].indices) worst = maxOf(worst, abs(t[w][k] - tags[w][k]))
                        for (k in i.indices) worst = maxOf(worst, abs(i[k] - ints[k]))
                    }
                }
            }
        }
        assertTrue(lines.size > 50, "lines: ${lines.size}")
        assertTrue(worst < 1e-3f, "max logit difference $worst")
    }
}
