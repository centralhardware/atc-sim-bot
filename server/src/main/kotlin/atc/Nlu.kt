package atc

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.exp

/**
 * Neural fallback for free-text instructions ("Malaysian one two tree, turn left heading two seven zero, descend
 * and maintain five thousand feet", "left 270 down 5k"). A char-CNN + BiGRU (ml/, ~1.3 MB ONNX) tags each word
 * with a BIO slot and predicts multi-label intents; this file turns the tags into [Cmd]s. It is tried only after
 * the strict grammar in [parseCommands] fails; a low-confidence or incomplete parse becomes [NluResult.SayAgain].
 */
sealed interface NluResult {
    /** [callsign] is the ICAO callsign if the text named one ("Malaysian 123" → "MAS123"). */
    data class Commands(val callsign: String?, val cmds: List<Cmd>, val confidence: Double) : NluResult
    data class SayAgain(val reason: String) : NluResult
}

@Serializable private data class Vocab(
    val chars: String, val maxChars: Int, val pad: Int, val unk: Int, val tags: List<String>, val intents: List<String>,
)

/** One tagged word: its text, BIO tag and the tag's probability. */
data class Tagged(val word: String, val tag: String, val p: Double)

class Nlu(private val def: AirspaceDef) {
    /** Hook for [parseLine]: one lazily loaded model per airspace. */
    object Shared {
        @Volatile private var cached: Nlu? = null
        fun get(def: AirspaceDef): Nlu = cached?.takeIf { it.def === def } ?: synchronized(this) { Nlu(def).also { cached = it } }
    }

    private val vocab = Json.decodeFromString<Vocab>(resource("vocab.json").decodeToString())
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession = env.createSession(resource("model.onnx"), OrtSession.SessionOptions())

    /** Raw model output: tagged words and intent probabilities. */
    fun infer(text: String): Pair<List<Tagged>, Map<String, Double>> {
        val toks = tokenize(text)
        if (toks.isEmpty()) return emptyList<Tagged>() to emptyMap()
        val c = vocab.maxChars
        val ids = LongArray(toks.size * c)
        toks.forEachIndexed { w, t ->
            t.take(c).forEachIndexed { i, ch -> ids[w * c + i] = vocab.chars.indexOf(ch).let { if (it < 0) vocab.unk.toLong() else it + 2L } }
        }
        val shape = longArrayOf(1, toks.size.toLong())
        OnnxTensor.createTensor(env, LongBuffer.wrap(ids), longArrayOf(1, toks.size.toLong(), c.toLong())).use { chars ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(toks.size) { 1f }), shape).use { mask ->
                session.run(mapOf("chars" to chars, "mask" to mask)).use { out ->
                    @Suppress("UNCHECKED_CAST")
                    val tags = (out[0].value as Array<Array<FloatArray>>)[0]
                    @Suppress("UNCHECKED_CAST")
                    val ints = (out[1].value as Array<FloatArray>)[0]
                    val tagged = toks.mapIndexed { w, t ->
                        val sm = softmax(tags[w]); val k = sm.indices.maxBy { sm[it] }
                        Tagged(t, vocab.tags[k], sm[k])
                    }
                    return tagged to vocab.intents.withIndex().associate { (i, n) -> n to 1.0 / (1 + exp(-ints[i].toDouble())) }
                }
            }
        }
    }

    fun parse(text: String): NluResult {
        val (tagged, intents) = infer(text)
        if (tagged.isEmpty()) return NluResult.SayAgain("empty")
        return decode(tagged, intents, def)
    }

    companion object {
        const val MIN_TAG_P = 0.6
        const val MIN_INTENT_MARGIN = 0.25 // |p - 0.5| for every intent

        fun tokenize(s: String) = s.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }

        private fun resource(name: String) =
            Nlu::class.java.getResourceAsStream("/nlu/$name")?.readBytes() ?: error("missing /nlu/$name")

        private fun softmax(x: FloatArray): DoubleArray {
            val m = x.max(); val e = x.map { exp((it - m).toDouble()) }; val s = e.sum()
            return e.map { it / s }.toDoubleArray()
        }

        data class Span(val label: String, val words: MutableList<String>, val start: Int)

        fun spans(tagged: List<Tagged>): List<Span> {
            val out = mutableListOf<Span>()
            var open = false
            for ((i, t) in tagged.withIndex()) {
                val label = t.tag.drop(2)
                when {
                    t.tag.startsWith("I-") && open && out.last().label == label -> out.last().words.add(t.word)
                    t.tag.startsWith("B-") || t.tag.startsWith("I-") -> { out += Span(label, mutableListOf(t.word), i); open = true }
                    else -> open = false
                }
            }
            return out
        }

        /** Turns model output into commands, or "say again" when it is unsure or a slot cannot be read. */
        private val SPEED_WORDS = setOf("speed", "spd", "knots", "kt", "kts", "reduce", "increase", "slow")
        private val REPORT_INTENTS = mapOf(
            "report_level" to ReportKind.LEVEL, "report_heading" to ReportKind.HEADING, "report_speed" to ReportKind.SPEED,
            "report_position" to ReportKind.POSITION, "report_intentions" to ReportKind.INTENTIONS,
            "report_established" to ReportKind.ESTABLISHED, "report_star" to ReportKind.STAR,
        )

        fun decode(tagged: List<Tagged>, intents: Map<String, Double>, def: AirspaceDef): NluResult {
            val weakTag = tagged.minOf { it.p }
            val weakIntent = intents.values.minOf { kotlin.math.abs(it - 0.5) }
            if (weakTag < MIN_TAG_P || weakIntent < MIN_INTENT_MARGIN) return NluResult.SayAgain("low confidence")
            val on = intents.filterValues { it > 0.5 }.keys
            if (on.isEmpty() || on == setOf("none")) return NluResult.SayAgain("no instruction")
            if ("say_again" in on) return NluResult.SayAgain("controller asked to say again")
            val sp = spans(tagged)
            var callsign: String? = null
            var dir: Char? = null
            var devDeg: Int? = null
            var rate: Int? = null
            var orbits: Int? = null
            val cmds = mutableListOf<Pair<Int, Cmd>>()
            for (s in sp) {
                val cmd: Cmd? = when (s.label) {
                    "CALLSIGN" -> { callsign = Normalize.callsign(s.words, def) ?: return NluResult.SayAgain("callsign"); null }
                    "LEFT" -> { dir = 'L'; null }
                    "RIGHT" -> { dir = 'R'; null }
                    "HDG" -> Normalize.heading(s.words)?.let { (h, d) -> Cmd.Heading(h, d ?: dir) }
                        ?: return NluResult.SayAgain("heading")
                    "ALT" -> Normalize.altitude(s.words)?.let { Cmd.Altitude(it) } ?: return NluResult.SayAgain("altitude")
                    "FL" -> Normalize.flightLevel(s.words)?.let { Cmd.Altitude(it * 100) } ?: return NluResult.SayAgain("flight level")
                    // a speed only with a speed word: a bare number next to a level verb is ambiguous → say again
                    "SPD" -> if (tagged.none { it.word in SPEED_WORDS } && s.words.none { it.startsWith("s") || it.endsWith("kt") })
                        return NluResult.SayAgain("speed without a speed word")
                        else Normalize.speed(s.words)?.let { Cmd.Speed(it) } ?: return NluResult.SayAgain("speed")
                    // a fix after "resume" names the STAR; after "hold" the hold fix; after an ILS runway its transition
                    "FIX" -> when {
                        "hold" in on -> Normalize.fix(s.words, def)?.let { Cmd.Hold(it) } ?: return NluResult.SayAgain("fix")
                        "direct" in on -> {
                            val f = Normalize.fix(s.words, def) ?: return NluResult.SayAgain("fix")
                            val prev = cmds.lastOrNull()?.second
                            if (prev is Cmd.Direct) { cmds[cmds.lastIndex] = cmds.last().first to prev.copy(then = prev.then + f); null }
                            else Cmd.Direct(f)
                        }
                        "ils" in on && cmds.lastOrNull()?.second.let { it is Cmd.Ils && it.via == null } -> {
                            val f = Normalize.fix(s.words, def) ?: return NluResult.SayAgain("fix")
                            val (i, ils) = cmds.last()
                            cmds[cmds.lastIndex] = i to (ils as Cmd.Ils).copy(via = f); null
                        }
                        else -> null
                    }
                    "RWY" -> Normalize.runway(s.words, def)?.let { rw ->
                        if ("expect_approach" in on && "ils" !in on) Cmd.Expect(rw) else Cmd.Ils(rw)
                    } ?: return NluResult.SayAgain("runway")
                    "DEG" -> { devDeg = Normalize.degrees(s.words) ?: return NluResult.SayAgain("degrees"); null }
                    "ORBITS" -> {
                        val w = s.words.first()
                        Regex("([lr])(\\d)").matchEntire(w)?.let { m -> dir = m.groupValues[1][0].uppercaseChar(); orbits = m.groupValues[2].toInt() }
                            ?: run { orbits = Normalize.orbitCount(s.words) ?: return NluResult.SayAgain("orbits") }
                        null
                    }
                    "RATE" -> { rate = Normalize.rate(s.words) ?: return NluResult.SayAgain("rate"); null }
                    else -> null
                }
                if (cmd != null) cmds += s.start to cmd
            }
            if ("resume_star" in on) cmds += (sp.firstOrNull { it.label == "FIX" && "direct" !in on }?.start ?: tagged.size) to Cmd.ResumeStar
            REPORT_INTENTS.forEach { (intent, kind) -> if (intent in on) cmds += tagged.size + 2 to Cmd.Report(kind) }
            if ("expedite" in on) cmds += tagged.size + 3 to Cmd.Expedite(rate)
            if ("deviation_approved" in on) cmds += tagged.size + 4 to Cmd.Deviation(true, devDeg, dir)
            else if ("deviation_unable" in on) cmds += tagged.size + 4 to Cmd.Deviation(false)
            if ("orbit" in on) {
                val d = dir ?: return NluResult.SayAgain("orbit direction")
                cmds += tagged.size + 5 to Cmd.Orbit(d, if ("orbit_until_advised" in on) null else orbits ?: 1)
            }
            if ("go_around" in on) cmds += tagged.size to Cmd.GoAround
            if ("handoff" in on) cmds += tagged.size + 1 to Cmd.Handoff
            // every predicted intent that needs a value must have produced one
            val need = mapOf("heading" to Cmd.Heading::class, "speed" to Cmd.Speed::class, "ils" to Cmd.Ils::class)
            for ((i, k) in need) if (i in on && cmds.none { k.isInstance(it.second) }) return NluResult.SayAgain(i)
            if ("expect_approach" in on && "ils" !in on && cmds.none { it.second is Cmd.Expect }) return NluResult.SayAgain("runway")
            if (("altitude" in on || "flight_level" in on) && cmds.none { it.second is Cmd.Altitude }) return NluResult.SayAgain("altitude")
            if (cmds.isEmpty()) return NluResult.SayAgain("nothing the sim can do")
            val conf = minOf(weakTag, 0.5 + weakIntent)
            return NluResult.Commands(callsign, cmds.sortedBy { it.first }.map { it.second }, conf)
        }
    }
}

/** Slot text → values. Spoken ICAO digits (tree, fife, niner), plain digits, "5k", "A50", "FL120", "32L". */
object Normalize {
    private val DIGIT = mapOf(
        "zero" to 0, "oh" to 0, "one" to 1, "wun" to 1, "two" to 2, "too" to 2, "three" to 3, "tree" to 3,
        "four" to 4, "fower" to 4, "five" to 5, "fife" to 5, "six" to 6, "seven" to 7, "eight" to 8, "ait" to 8,
        "nine" to 9, "niner" to 9,
    )
    private val TEEN = mapOf("ten" to 10, "eleven" to 11, "twelve" to 12, "thirteen" to 13, "fourteen" to 14, "fifteen" to 15)
    private val SIDE = mapOf("left" to "L", "right" to "R", "center" to "C", "centre" to "C", "l" to "L", "r" to "R", "c" to "C")

    /** Concatenated digits of the words; letters around digits ("h270", "250kt") are ignored. */
    private fun digits(words: List<String>): String? {
        val sb = StringBuilder()
        for (w in words) {
            DIGIT[w]?.let { sb.append(it) } ?: Regex("\\d+").find(w)?.let { sb.append(it.value) }
        }
        return sb.toString().ifEmpty { null }
    }

    fun heading(words: List<String>): Pair<Int, Char?>? {
        val first = words.first()
        val dir = if (Regex("[lr]\\d+").matches(first)) first[0].uppercaseChar() else null
        val h = digits(words)?.toIntOrNull()?.takeIf { it in 1..360 } ?: return null
        return h to dir
    }

    fun altitude(words: List<String>): Int? {
        var total = 0; var pending = StringBuilder(); var multiplied = false
        fun flush(mul: Int) { total += (pending.toString().toIntOrNull() ?: if (mul == 100) return else 1) * mul; pending = StringBuilder(); multiplied = true }
        for (w in words) {
            when {
                w == "thousand" -> flush(1000)
                w == "hundred" -> flush(100)
                w == "k" -> flush(1000)
                Regex("\\d+(\\.\\d+)?k").matches(w) -> { total += (w.dropLast(1).toDouble() * 1000).toInt(); multiplied = true }
                Regex("a\\d{1,3}").matches(w) -> { total += w.drop(1).toInt() * 100; multiplied = true }
                w in TEEN -> pending.append(TEEN.getValue(w))
                w in DIGIT -> pending.append(DIGIT.getValue(w))
                Regex("\\d+").matches(w) -> pending.append(w)
            }
        }
        val rest = pending.toString().toIntOrNull()
        if (rest != null) total += if (!multiplied && rest <= 250) rest * 100 else rest
        return total.takeIf { it in 500..45000 }
    }

    fun orbitCount(words: List<String>): Int? =
        if (words.first() == "a") 1 else digits(words)?.toIntOrNull()?.takeIf { it in 1..5 }

    fun degrees(words: List<String>) = digits(words)?.toIntOrNull()?.takeIf { it in 1..90 }

    /** "3000", "3 thousand", "tree zero zero zero" feet per minute. */
    fun rate(words: List<String>): Int? {
        val d = digits(words)?.toIntOrNull() ?: return null
        return (if ("thousand" in words) d * 1000 else d).takeIf { it in 500..6000 }
    }

    fun flightLevel(words: List<String>) = digits(words)?.toIntOrNull()?.takeIf { it in 10..450 }

    fun speed(words: List<String>) = digits(words)?.toIntOrNull()?.takeIf { it in 100..400 }

    fun fix(words: List<String>, def: AirspaceDef): String? {
        val names = def.fixes.map { it.name }
        // phonetically spelled ("victor kilo lima") → first letters, else the words joined
        val spelled = words.size > 1 && words.all { (it.length > 2 && it.all(Char::isLetter)) || it in DIGIT }
        val raw = if (spelled) words.joinToString("") { w -> DIGIT[w]?.toString() ?: w.take(1) } else words.joinToString("")
        val u = raw.uppercase()
        names.firstOrNull { it == u }?.let { return it }
        val best = names.minBy { levenshtein(it, u) }
        return best.takeIf { levenshtein(it, u) <= if (it.length <= 3) 0 else 2 }
    }

    fun runway(words: List<String>, def: AirspaceDef): String? {
        val joined = words.joinToString(" ").removePrefix("ils").trim()
        val num = digits(words) ?: return null
        val side = words.mapNotNull { w -> SIDE[w] ?: Regex("\\d+([lrc])$").find(w)?.groupValues?.get(1)?.uppercase() }.lastOrNull() ?: ""
        val id = num.padStart(2, '0') + side
        return def.runways.firstOrNull { it.id == id }?.id ?: def.runways.firstOrNull { it.id == joined.uppercase() }?.id
    }

    fun callsign(words: List<String>, def: AirspaceDef): String? {
        if (words.size == 1) Regex("([a-z]{3})(\\d{1,4})").matchEntire(words[0])?.let { m ->
            return def.airlines.firstOrNull { it.icao.equals(m.groupValues[1], true) }?.let { it.icao + m.groupValues[2] }
        }
        val num = digits(words) ?: return null
        val name = words.filter { it !in DIGIT && !it.any(Char::isDigit) }.joinToString(" ")
        val airline = def.airlines.minBy { minOf(levenshtein(it.telephony.lowercase(), name), levenshtein(it.icao.lowercase(), name)) }
        val d = minOf(levenshtein(airline.telephony.lowercase(), name), levenshtein(airline.icao.lowercase(), name))
        return if (d <= 2) airline.icao + num.trimStart('0').ifEmpty { "0" } else null
    }

    fun levenshtein(a: String, b: String): Int {
        val x = a.lowercase(); val y = b.lowercase()
        var prev = IntArray(y.length + 1) { it }
        for (i in 1..x.length) {
            val cur = IntArray(y.length + 1); cur[0] = i
            for (j in 1..y.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (x[i - 1] == y[j - 1]) 0 else 1)
            prev = cur
        }
        return prev[y.length]
    }
}

/** The full resolution order on the server: short grammar → phrases → the NLU model. */
fun parseLine(text: String, air: Airspace): List<Cmd>? =
    parseLine(text) { (Nlu.Shared.get(air.def).parse(it) as? NluResult.Commands)?.cmds }
