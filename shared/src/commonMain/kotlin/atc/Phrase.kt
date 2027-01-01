package atc

import kotlin.math.roundToInt

/** ICAO radiotelephony rendering (Annex 10 Vol II / Doc 9432 digit pronunciation). */
object Phrase {
    private val DIGITS = listOf("zero", "one", "two", "tree", "four", "five", "six", "seven", "eight", "niner")

    fun digits(s: String) = s.filter { it.isDigit() }.map { DIGITS[it - '0'] }.joinToString(" ")
    fun digits(n: Int) = digits(n.toString())
    /** "RUSBU 1D" → "RUSBU one delta" */
    fun procedure(name: String) = "${name.substringBefore(' ')} ${digits(name.substringAfter(' '))} ${phonetic(name.last()).lowercase()}"

    /** "Malaysian one two tree" — telephony designator plus the flight number digit by digit. */
    fun callsign(p: Plane) = "${p.telephony} ${flightNumber(p.callsign.dropWhile { it.isLetter() })}"

    /** "370" → "tree seven zero", "68K" → "six eight kilo". */
    fun flightNumber(n: String) = n.map { if (it.isDigit()) DIGITS[it - '0'] else phonetic(it).lowercase() }.joinToString(" ")

    fun heading(h: Double) = "heading ${digits("%03d".fmt(h.roundToInt().let { if (it == 0) 360 else it }))}"

    /** "flight level one two zero" above the transition altitude, else "four thousand five hundred feet". */
    fun level(ft: Double): String {
        if (ft >= TRANSITION_ALT) return "flight level ${digits("%03d".fmt((ft / 100).roundToInt()))}"
        val rounded = (ft / 100).roundToInt() * 100
        val thousands = rounded / 1000
        val hundreds = rounded % 1000 / 100
        val parts = mutableListOf<String>()
        if (thousands > 0) parts += "${digits(thousands)} thousand"
        if (hundreds > 0) parts += "${digits(hundreds)} hundred"
        if (parts.isEmpty()) parts += "zero"
        return parts.joinToString(" ") + " feet"
    }

    fun speed(kt: Double) = "${digits(kt.roundToInt())} knots"

    fun runway(id: String): String {
        val side = when (id.lastOrNull()) { 'L' -> " left"; 'R' -> " right"; 'C' -> " centre"; else -> "" }
        return "runway ${digits(id)}$side"
    }

    fun turn(dir: Char?) = when (dir) { 'L' -> "turn left "; 'R' -> "turn right "; else -> "" }
}

// ---- full-phrase input ----

private val NUMBER_WORDS = mapOf(
    "zero" to 0, "one" to 1, "two" to 2, "three" to 3, "tree" to 3, "four" to 4, "five" to 5, "fife" to 5,
    "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "niner" to 9,
)

/**
 * Normalises spoken numbers: digit words are concatenated ("two seven zero" → 270), "thousand"/"hundred"
 * scale them ("tree thousand five hundred" → 3500), "left"/"right" after a runway number become L/R.
 */
fun normalisePhrase(text: String): String {
    val words = text.lowercase().replace(Regex("[,.;:!?]"), " ").split(Regex("\\s+")).filter { it.isNotEmpty() }
    val out = mutableListOf<String>()
    var i = 0
    while (i < words.size) {
        val w = words[i]
        if (w in NUMBER_WORDS || w.all { it.isDigit() }) {
            var total = 0
            var current = StringBuilder()
            while (i < words.size) {
                val x = words[i]
                when {
                    x in NUMBER_WORDS -> current.append(NUMBER_WORDS.getValue(x))
                    x.all { it.isDigit() } -> current.append(x)
                    x == "thousand" && current.isNotEmpty() -> { total += current.toString().toInt() * 1000; current = StringBuilder() }
                    x == "hundred" && current.isNotEmpty() -> { total += current.toString().toInt() * 100; current = StringBuilder() }
                    else -> break
                }
                i++
            }
            out += (total + (current.toString().toIntOrNull() ?: 0)).let {
                if (total == 0) current.toString() else it.toString()
            }
            continue
        }
        out += canonicalWord(w)
        i++
    }
    return out.joinToString(" ")
}

/** Words of the instruction grammar; a typed word within a small edit distance is read as one of them. */
private val KEYWORDS = listOf(
    "climb", "descend", "maintain", "heading", "speed", "direct", "proceed", "cleared", "approach", "runway",
    "contact", "tower", "resume", "reduce", "increase", "knots", "level", "flight", "around", "report", "confirm",
    "height", "altitude", "position", "distance", "intentions", "established", "expect", "vectors", "deviation", "approved", "expedite", "published", "holding", "orbit", "orbits", "advised", "roger", "affirm", "negative", "via", "except", "restriction", "discretion", "normal", "comply", "restrictions", "arrival",
    // real words one edit from another keyword: listed so they are kept ("lower" is not a typo of "tower")
    "lower", "higher", "further", "released", "release", "departures",
)

private fun editDistance(a: String, b: String): Int {
    val d = IntArray(b.length + 1) { it }
    for (i in 1..a.length) {
        var prev = d[0]; d[0] = i
        for (j in 1..b.length) {
            val cur = d[j]
            d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = cur
        }
    }
    return d[b.length]
}

/** "decent" → "descend", "clime" → "climb": up to 1 edit for short words, 2 for words of 6+ letters. */
fun canonicalWord(w: String): String {
    if (w.length < 4 || w.any { !it.isLetter() } || w in KEYWORDS) return w
    val limit = if (w.length >= 6) 2 else 1
    return KEYWORDS.map { it to editDistance(w, it) }.filter { it.second <= limit }.minByOrNull { it.second }?.first ?: w
}

private data class PhraseRule(val regex: Regex, val make: (MatchResult) -> Cmd?)

private val PHRASE_RULES = listOf(
    PhraseRule(Regex("""(?:turn (left|right) )?heading (\d{1,3})""")) { m ->
        m.groupValues[2].toInt().takeIf { it in 1..360 }?.let { Cmd.Heading(it, m.groupValues[1].firstOrNull()?.uppercaseChar()) }
    },
    PhraseRule(Regex("""(?:climb|descend|maintain)(?: and maintain)?(?: to)? (?:flight level|fl) (\d{2,3})""")) { m ->
        Cmd.Altitude(m.groupValues[1].toInt() * 100)
    },
    PhraseRule(Regex("""(?:climb|descend|maintain)(?: and maintain)?(?: to)?(?: altitude)? (\d{4,5})(?: feet| ft)?""")) { m ->
        Cmd.Altitude(m.groupValues[1].toInt())
    },
    // a bare number after climb/descend is in hundreds of feet: "descend 200" = FL200, "descend 50" = 5000 ft
    PhraseRule(Regex("""(?:climb|descend)(?: and maintain)?(?: to)? (\d{2,3})(?!\d)(?! ?(?:feet|ft|knots|kt))""")) { m ->
        m.groupValues[1].toInt().takeIf { it in 20..450 }?.let { Cmd.Altitude(it * 100) }
    },
    PhraseRule(Regex("""expect(?: vectors)?(?: (?:for )?(?:the )?ils)?(?: approach)?(?: runway)? (\d\d)(?: ?(l|r|c|left|right|centre|center)\b)?""")) { m ->
        Cmd.Expect(m.groupValues[1] + m.groupValues[2].take(1).uppercase())
    },
    PhraseRule(Regex("""deviation (?:approved|ok)(?: up to (\d{1,2}) degrees? (left|right))?(?: of track)?""")) { m ->
        Cmd.Deviation(true, m.groupValues[1].toIntOrNull(), m.groupValues[2].firstOrNull()?.uppercaseChar())
    },
    PhraseRule(Regex("""(?:unable|negative) deviation|deviation (?:not approved|unable|denied)""")) { Cmd.Deviation(false) },
    // a bare approval answers the plane's pending request; "deviation approved", "high speed approved" match their own rules first
    PhraseRule(Regex("""(?<!not )\bapproved(?: as requested)?\b""")) { Cmd.Approve },
    // coordination with tower
    PhraseRule(Regex("""\b(?:not released|no release|hold for release)\b""")) { Cmd.NoRelease },
    PhraseRule(Regex("""(?<!not |no |for )\breleased?\b""")) { Cmd.Release },
    PhraseRule(Regex("""\bstop (?:all )?departures\b""")) { Cmd.StopDepartures },
    PhraseRule(Regex("""\bresume departures\b|\bdepartures (?:may )?resume\b""")) { Cmd.ResumeDepartures },
    PhraseRule(Regex("""descend via (?:the )?(?:star|standard arrival|(?!to\b|except\b)[a-z]{5}(?: \d)?(?: (?!to\b|except\b|arrival\b)[a-z]+)?)(?: arrival)?""" +
        """(?:,? to (?:flight level |fl )?(\d{2,5})(?: feet| ft)?)?""" +
        """(?:,? except (?:maintain )?(?:(\d{3}) (?:knots|kt)|(?:not below |level |altitude )?(?:flight level |fl )?(\d{2,5})(?: feet| ft)?))?""")) { m ->
        fun ft(s: String) = s.toIntOrNull()?.let { if (it < 1000) it * 100 else it }
        Cmd.DescendVia(ft(m.groupValues[1]) ?: ft(m.groupValues[3]), m.groupValues[2].toIntOrNull())
    },
    PhraseRule(Regex("""climb via (?:the )?(?:sid|standard departure|[a-z]{5}(?: \d)?(?: [a-z]+)?)(?: departure)?(?:,? to (?:flight level |fl )?(\d{2,5})(?: feet| ft)?)?""")) { m ->
        Cmd.ClimbVia(m.groupValues[1].toIntOrNull()?.let { if (it < 1000) it * 100 else it })
    },
    PhraseRule(Regex("""expect (?:direct|higher|lower|further climb|further descent|high speed|climb|descent|the visual|visual)[a-z ]*? in (\d{1,3}) (miles|mile|nm|minutes|minute|min|mins)\b""")) { m ->
        val n = m.groupValues[1].toInt()
        if (m.groupValues[2].startsWith("min")) Cmd.Refuse(inMin = n) else Cmd.Refuse(inNm = n)
    },
    PhraseRule(Regex("""no speed restrictions?|high speed approved|speed (?:at )?your discretion""")) { Cmd.NoSpeedRestriction },
    PhraseRule(Regex("""resume normal speed|comply with (?:the )?published speed restrictions?""")) { Cmd.ResumeNormalSpeed },
    PhraseRule(Regex("""\bunable\b(?! deviation)""")) { Cmd.Refuse() },
    PhraseRule(Regex("""\b(?:roger|copied|copy)\b""")) { Cmd.Ack(AckKind.ROGER) },
    PhraseRule(Regex("""\baffirm(?:ative)?\b""")) { Cmd.Ack(AckKind.AFFIRM) },
    PhraseRule(Regex("""\bnegative\b(?! deviation)""")) { Cmd.Ack(AckKind.NEGATIVE) },
    PhraseRule(Regex("""^(?:readback )?correct$""")) { Cmd.Ack(AckKind.CORRECT) },
    PhraseRule(Regex("""expedite(?: (?:descent|climb|your descent|your climb))?(?: (?:to|through) (?:flight level |fl )?\d{2,5}(?: feet| ft)?)?""")) { Cmd.Expedite() },
    PhraseRule(Regex("""(?:descend|climb)?(?: at)? (\d{3,4}) (?:feet per minute|fpm|ft per minute|feet a minute)(?: or (?:greater|more))?""")) { m ->
        m.groupValues[1].toInt().takeIf { it in 500..6000 }?.let { Cmd.Expedite(it) }
    },
    PhraseRule(Regex("""(?:make |continue )?(?:(one|two|three|a|\d) )?(?:(left|right) )?orbits?(?: (left|right))?(?: for spacing)?( until advised| orbiting until advised)?""")) { m ->
        val dir = (m.groupValues[2].ifEmpty { m.groupValues[3] }).firstOrNull()?.uppercaseChar() ?: return@PhraseRule null
        val n = when (m.groupValues[1]) { "", "one", "a" -> 1; "two" -> 2; "three" -> 3; else -> m.groupValues[1].toInt() }
        Cmd.Orbit(dir, if (m.groupValues[4].isNotEmpty() || m.value.startsWith("continue")) null else n)
    },
    // a speed needs a speed word: a bare number is never read as a speed
    PhraseRule(Regex("""(?:reduce |increase )?speed(?: to)? (\d{3})(?: knots| kt)?""")) { m -> Cmd.Speed(m.groupValues[1].toInt()) },
    PhraseRule(Regex("""(?:report|advise)(?: the)? (?:field|airport|runway) in sight""")) { Cmd.Report(ReportKind.FIELD_IN_SIGHT) },
    PhraseRule(Regex("""cleared (?:for )?(?:the )?visual(?: approach)?(?: runway)? (\d{2})(?: ?(l|r|c|left|right|centre|center)\b)?""")) { m ->
        Cmd.Visual(m.groupValues[1] + (m.groupValues[2].firstOrNull()?.uppercaseChar()?.toString() ?: ""))
    },
    PhraseRule(Regex("""(?:report|say|confirm)(?: your)? (height|altitude|flight level|level|heading|speed|airspeed|position|distance|intentions|established|star|arrival)""")) { m ->
        Cmd.Report(when (m.groupValues[1]) {
            "height", "altitude", "level", "flight level" -> ReportKind.LEVEL
            "heading" -> ReportKind.HEADING
            "speed", "airspeed" -> ReportKind.SPEED
            "position", "distance" -> ReportKind.POSITION
            "intentions" -> ReportKind.INTENTIONS
            "established" -> ReportKind.ESTABLISHED
            else -> ReportKind.STAR
        })
    },
    PhraseRule(Regex("""(?:proceed )?direct(?: to)? ([a-z]{2,5}(?: ?\d{1,3})?)((?: (?:then|and then|after) (?:direct )?(?:to )?(?!(?:resume|descend|climb|maintain|turn|reduce|increase|speed|cleared|contact|expect|heading|fly|report|say|left|right)\b)(?![a-z]{5}(?: \d ?[a-z]+)? arrival)[a-z]{2,5}(?: ?\d{1,3})?)*)""")) { m ->
        val then = Regex("""(?:then|after) (?:direct )?(?:to )?(?!(?:resume|descend|climb|maintain|turn|reduce|increase|speed|cleared|contact|expect|heading|fly|report|say|left|right)\b)(?![a-z]{5}(?: \d ?[a-z]+)? arrival)([a-z]{2,5}(?: ?\d{1,3})?)""").findAll(m.groupValues[2])
            .map { it.groupValues[1].replace(" ", "").uppercase() }.toList()
        Cmd.Direct(m.groupValues[1].replace(" ", "").uppercase(), then)
    },
    PhraseRule(Regex("""cleared (?:for )?(?:the )?ils(?: approach)?(?: runway)? (\d{2})(?: ?(l|r|c|left|right|centre|center)\b)? via ([a-z]{2,5}(?: ?\d{1,3})?)""")) { m ->
        Cmd.Ils(m.groupValues[1] + (m.groupValues[2].firstOrNull()?.uppercaseChar()?.toString() ?: ""), m.groupValues[3].replace(" ", "").uppercase())
    },
    PhraseRule(Regex("""hold (?:at|over) ([a-z]{2,5}(?: ?\d{1,3})?)(?: as published)?""")) { m -> Cmd.Hold(m.groupValues[1].replace(" ", "").uppercase()) },
    PhraseRule(Regex("""cleared (?:for )?(?:the )?ils(?: approach)?(?: runway)? (\d{2})(?: ?(l|r|c|left|right|centre|center)\b)?""")) { m ->
        Cmd.Ils(m.groupValues[1] + (m.groupValues[2].firstOrNull()?.uppercaseChar()?.toString() ?: ""))
    },
    PhraseRule(Regex("""go around""")) { Cmd.GoAround },
    // any airport's tower by name: "contact hong kong tower"
    PhraseRule(Regex("""contact (?:[a-z]+ ){0,3}tower""")) { Cmd.Handoff },
    PhraseRule(Regex("""resume (?:the )?(?:star|own navigation)""")) { Cmd.ResumeStar },
    // a STAR by name, "kakak 3 juliett arrival" / "kakak 3j arrival": checked against the airspace's STARs when applied
    // or by its fix alone, "cleared pulip arrival", when that names one STAR (resolved when applied)
    PhraseRule(Regex("""\b([a-z]{5})(?: (\d) ?([a-z]+))? arrival""")) { m ->
        val fix = m.groupValues[1].uppercase()
        Cmd.Star(if (m.groupValues[2].isEmpty()) fix else "$fix ${m.groupValues[2]}${m.groupValues[3].first().uppercaseChar()}")
    },
)

/** For HelpTest: the phrase rules matching [text], by index, and how many there are. */
fun phraseRulesMatching(text: String): Set<Int> =
    normalisePhrase(text).let { n -> PHRASE_RULES.indices.filter { PHRASE_RULES[it].regex.containsMatchIn(n) }.toSet() }
val PHRASE_RULE_COUNT: Int get() = PHRASE_RULES.size

/** Deterministic parser for full radiotelephony phrases. Returns null if nothing in the text is an instruction. */
fun parsePhrase(text: String): List<Cmd>? {
    val norm = normalisePhrase(text)
    val found = PHRASE_RULES.flatMap { r -> r.regex.findAll(norm).mapNotNull { m -> r.make(m)?.let { m.range to it } } }
    // keep the first rule's match per start, and drop matches inside an already kept one
    // ("expect ils approach runway 32l" must not also read as an ILS clearance)
    val kept = mutableListOf<Pair<IntRange, Cmd>>()
    for (f in found.sortedBy { it.first.first }) if (kept.none { f.first.first in it.first }) kept += f
    return kept.map { it.second }.ifEmpty { null }
}

/** Strips a leading "<telephony> <number>" and returns the ICAO callsign it names, if any. */
fun splitCallsign(text: String, air: Airspace): Pair<String, String>? {
    val norm = normalisePhrase(text)
    for (a in air.def.airlines) {
        val m = Regex("""^${Regex.escape(a.telephony.lowercase())} (\d{1,4})\b\s*(.*)$""").find(norm) ?: continue
        // an alphanumeric flight number: "red cap 68 kilo" = AXM68K
        val rest = m.groupValues[2]
        val word = rest.substringBefore(' ')
        if (word.length > 2 && phonetic(word[0]).equals(word, ignoreCase = true))
            return (a.icao + m.groupValues[1] + word[0].uppercaseChar()) to rest.substringAfter(' ', "")
        return (a.icao + m.groupValues[1]) to rest
    }
    return null
}

/** Resolution order: short grammar → full phrases → [fallback] (the server's NLU model) → null = "say again". */
fun parseLine(text: String, fallback: (String) -> List<Cmd>? = { null }): List<Cmd>? =
    parseCommands(text) ?: parsePhrase(text) ?: fallback(text)
