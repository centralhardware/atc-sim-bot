package atc

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.tanh

/**
 * The NLU network (ml/model.py) as a plain forward pass, so it runs the same in the browser and on the JVM:
 * char embedding → 3 convolutions (max over chars) → projection → 2-layer BiGRU over words → a tag per word and
 * multi-label intents from [mean, max] over words. Weights come from nlu/weights.json (tools/nlu_weights.py).
 */
class NluModel(weightsJson: String) {
    @Serializable private class T(val shape: List<Int>, val data: String)

    private class Tensor(val shape: List<Int>, val v: FloatArray) {
        operator fun get(i: Int) = v[i]
    }

    @OptIn(ExperimentalEncodingApi::class)
    private val w: Map<String, Tensor> = Json.decodeFromString<Map<String, T>>(weightsJson).mapValues { (_, t) ->
        val b = Base64.decode(t.data)
        Tensor(t.shape, FloatArray(b.size / 4) { i ->
            val o = i * 4
            Float.fromBits((b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or ((b[o + 2].toInt() and 0xff) shl 16) or (b[o + 3].toInt() shl 24))
        })
    }

    private fun t(name: String) = w[name] ?: error("nlu weights: missing $name")
    private val emb = t("emb")
    private val ce = emb.shape[1]
    private val convs = (0 until 3).map { t("conv$it.w") to t("conv$it.b") }
    private val proj = t("proj.w") to t("proj.b")
    private val grus = (0 until 2).map { Triple(t("gru$it.W"), t("gru$it.R"), t("gru$it.B")) }
    private val tag = t("tag.w") to t("tag.b")
    private val intent = t("intent.w") to t("intent.b")
    private val h = proj.first.shape[0]

    /** Logits for one sentence: [words][tags] and [intents]. [chars] holds maxChars char ids per word (0 = padding). */
    fun run(chars: Array<IntArray>): Pair<Array<FloatArray>, FloatArray> {
        var y = Array(chars.size) { word(chars[it]) }
        for ((W, R, B) in grus) {
            val f = gru(y, W, R, B, 0, false); val b = gru(y, W, R, B, 1, true)
            y = Array(y.size) { f[it] + b[it] }
        }
        val d = y[0].size
        val (tw, tb) = tag
        val nTags = tb.v.size
        val tags = Array(y.size) { s -> FloatArray(nTags) { k -> var a = tb[k]; for (i in 0 until d) a += y[s][i] * tw[i * nTags + k]; a } }
        val pooled = FloatArray(2 * d)
        for (i in 0 until d) {
            var sum = 0f; var mx = Float.NEGATIVE_INFINITY
            for (s in y.indices) { sum += y[s][i]; mx = max(mx, y[s][i]) }
            pooled[i] = sum / y.size; pooled[d + i] = mx
        }
        return tags to linear(intent.first, intent.second, pooled)
    }

    /** Char-CNN word encoder: [h] features for one word. */
    private fun word(ids: IntArray): FloatArray {
        val c = ids.size
        val x = Array(ce) { e -> FloatArray(c) { emb[ids[it] * ce + e] } }
        val feats = FloatArray(convs.sumOf { it.second.v.size })
        var off = 0
        for ((cw, cb) in convs) {
            val out = cw.shape[0]; val k = cw.shape[2]; val p = k / 2; val len = c + 2 * p - k + 1
            for (o in 0 until out) {
                var best = 0f // relu then max: never below 0
                for (s in 0 until len) {
                    var a = cb[o]
                    for (e in 0 until ce) for (j in 0 until k) {
                        val pos = s + j - p
                        if (pos in 0 until c) a += cw[(o * ce + e) * k + j] * x[e][pos]
                    }
                    best = max(best, a)
                }
                feats[off + o] = best
            }
            off += out
        }
        return linear(proj.first, proj.second, feats).also { for (i in it.indices) it[i] = max(it[i], 0f) }
    }

    /** One direction of an ONNX GRU (gates z, r, n; linear_before_reset), starting from zeros. */
    private fun gru(x: Array<FloatArray>, W: Tensor, R: Tensor, B: Tensor, dir: Int, reverse: Boolean): Array<FloatArray> {
        val inp = W.shape[2]; val g = 3 * h
        val wo = dir * g * inp; val ro = dir * g * h; val bo = dir * 2 * g
        var hs = FloatArray(h)
        val out = arrayOfNulls<FloatArray>(x.size)
        for (n in x.indices) {
            val s = if (reverse) x.size - 1 - n else n
            val gx = FloatArray(g) { r -> var a = B[bo + r]; for (i in 0 until inp) a += W[wo + r * inp + i] * x[s][i]; a }
            val gh = FloatArray(g) { r -> var a = B[bo + g + r]; for (i in 0 until h) a += R[ro + r * h + i] * hs[i]; a }
            val prev = hs
            hs = FloatArray(h) { i ->
                val z = sigmoid(gx[i] + gh[i]); val r = sigmoid(gx[h + i] + gh[h + i])
                val nn = tanh(gx[2 * h + i] + r * gh[2 * h + i])
                (1 - z) * nn + z * prev[i]
            }
            out[s] = hs
        }
        return Array(x.size) { out[it]!! }
    }

    private fun linear(wt: Tensor, b: Tensor, x: FloatArray): FloatArray {
        val n = wt.shape[1]
        return FloatArray(wt.shape[0]) { o -> var a = b[o]; for (i in 0 until n) a += wt[o * n + i] * x[i]; a }
    }

    private fun sigmoid(v: Float) = 1f / (1f + exp(-v))
}
