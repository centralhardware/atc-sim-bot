package atc

/**
 * The HELP page's content. Every example is a real input: HelpTest parses each one (short forms with
 * [parseCommands], phrases with [parsePhrase]) and checks it gives the command kind its entry is about, that every
 * phrase rule is matched by some example and every [Cmd] kind has an entry. So the page can't drift from the parser.
 * Names in braces are filled from the airspace: {CS} a callsign, {FIX}/{FIX2} STAR fixes, {STAR} a STAR, {RWY} a runway.
 */
data class HelpEntry(val title: String, val what: String, val short: List<String>, val phrases: List<String>, val kind: String)
data class HelpSection(val title: String, val text: String, val entries: List<HelpEntry>)

private fun e(kind: String, title: String, what: String, short: List<String>, phrases: List<String>) = HelpEntry(title, what, short, phrases, kind)

private val HELP = listOf(
    HelpSection("Talking to an aircraft",
        "Start with the callsign, then one or more instructions, written or spoken: \"{CS_SPOKEN}, descend flight level 80, " +
            "reduce speed 210\". Clicking a plane fills in its callsign. Short forms (H270, A40, S210) work the same as full phrases.",
        listOf(
            e("Ack", "Acknowledge", "Roger, affirm, negative or correct. No clearance; \"negative\" plus an instruction corrects a wrong readback.",
                listOf("R", "AFF", "NEG", "CORRECT"), listOf("roger", "affirm", "negative", "correct")),
            e("Report", "Ask for information", "The pilot answers with the current value; nothing changes.",
                listOf("?A", "?H", "?S", "?P", "?I", "?F"),
                listOf("say altitude", "say heading", "say speed", "report position", "say intentions", "report established", "confirm star", "report field in sight")),
        )),
    HelpSection("Vectors, altitude and speed",
        "A heading takes the aircraft off its STAR (or SID) onto vectors; it holds it until told otherwise. Altitudes from 2000 ft " +
            "to FL250. Below FL100 aircraft keep to 250 kt unless given a speed or \"no speed restriction\".",
        listOf(
            e("Heading", "Heading", "Fly a heading, optionally turning a given way.", listOf("H270", "L090", "R180"),
                listOf("turn left heading 270", "heading 090")),
            e("Altitude", "Climb or descend", "To an altitude or flight level. A bare number after climb/descend is in hundreds of feet.",
                listOf("A40", "FL80", "A60"), listOf("descend and maintain flight level 80", "climb and maintain 6000 feet", "descend 50")),
            e("Expedite", "Expedite", "Climb or descend faster to the cleared level, or at a given rate.", listOf("A30 X", "EXD"),
                listOf("expedite descent", "descend at 2000 feet per minute or greater")),
            e("Speed", "Speed", "An indicated airspeed in knots (needs the word speed).", listOf("S210"),
                listOf("reduce speed 210 knots", "speed 180")),
            e("NoSpeedRestriction", "No speed restriction", "Lifts the 250 kt and STAR speed limits until the approach.", listOf("NSR"),
                listOf("no speed restriction", "high speed approved")),
            e("ResumeNormalSpeed", "Resume normal speed", "Back to the published speed restrictions.", listOf("RNS"),
                listOf("resume normal speed", "comply with published speed restrictions")),
            e("Orbit", "Orbit", "Delaying 360° turns, one by default or until advised.", listOf("ORB L", "ORB R2", "ORB L*"),
                listOf("make one left orbit", "orbit right until advised")),
        )),
    HelpSection("STARs and routing",
        "Arrivals enter on a STAR ({STARS}) ending at {LAST}. On the STAR they fly its fixes; \"descend via STAR\" also gives " +
            "them its altitudes. A different STAR can be assigned by name; the aircraft joins it at its nearest fix, or at the fix " +
            "you just sent it direct to. Direct to a fix further down the STAR keeps the STAR.",
        listOf(
            e("Direct", "Direct to a fix", "Direct to a fix, optionally then others.", listOf("DCT {FIX}", "DCT {FIX} {FIX2}"),
                listOf("proceed direct {FIX}", "direct {FIX} then {FIX2}")),
            e("Star", "Assign a STAR", "A different STAR by its name.", emptyList(),
                listOf("cleared {STAR} arrival", "proceed direct {STAR_FIX} then {STAR} arrival")),
            e("ResumeStar", "Resume the STAR", "Back onto the STAR from vectors, at the nearest fix ahead (lateral only).", listOf("RS"),
                listOf("resume star", "resume own navigation")),
            e("DescendVia", "Descend via the STAR", "Its published altitudes and speeds, optionally to a level or with an exception.", listOf("DVS", "DVS A40"),
                listOf("descend via star", "descend via {STAR_SPOKEN} to 4000 feet", "descend via star except maintain 250 knots")),
            e("Hold", "Hold", "At a fix, as published.", listOf("HOLD {LAST}"), listOf("hold at {LAST} as published")),
            e("Expect", "Expect a runway", "Changes the planned runway only.", listOf("EXP {RWY}", "EXP ILS {RWY}"), listOf("expect ILS approach runway {RWY}")),
        )),
    HelpSection("Approach and handoff",
        "Vector the aircraft to intercept the localiser (within about 30° and below the glide path), clear it for the ILS, and " +
            "hand it to tower once established. Visual approaches need the field in sight. Keep 3 NM or 1000 ft between aircraft, and " +
            "wake spacing on final (5 NM behind a heavy).",
        listOf(
            e("Ils", "ILS approach", "Cleared for the ILS, optionally via an approach transition.", listOf("ILS {RWY}", "ILS {RWY} VIA {LAST}"),
                listOf("cleared ILS approach runway {RWY_SPOKEN}", "cleared ILS approach runway {RWY} via {LAST}")),
            e("Visual", "Visual approach", "Cleared for a visual approach.", listOf("VIS {RWY}"), listOf("cleared visual approach runway {RWY}")),
            e("Handoff", "Hand off to tower", "Once established on the localiser.", listOf("HO"), listOf("contact tower 118.8")),
            e("GoAround", "Go around", "Missed approach: runway heading, climb to 3000 ft.", listOf("GA"), listOf("go around")),
        )),
    HelpSection("Requests and weather",
        "Pilots ask for things: a shortcut, lower, a visual approach, a deviation around a storm cell. Answer \"approved\" to grant " +
            "what they asked for, \"unable\" to refuse (\"expect … in 10 miles\" says when to ask again). A cell ahead without an " +
            "approved deviation and the crew deviates on its own.",
        listOf(
            e("Approve", "Approve the request", "Grants the pending request (a deviation, or the clearance the request names).", emptyList(),
                listOf("approved", "approved as requested")),
            e("Refuse", "Refuse the request", "Optionally saying when they may ask again.", listOf("UNABLE"),
                listOf("unable", "expect lower in 10 miles", "expect direct in 5 minutes")),
            e("Deviation", "Weather deviation", "Approve (optionally limited) or refuse a deviation.", listOf("DEV OK", "DEV OK L20", "DEV NO"),
                listOf("deviation approved", "deviation approved up to 20 degrees left", "unable deviation")),
        )),
    HelpSection("Scoring",
        "Arrivals: landed +10 (+5 without a handoff), handed to tower +2, emergency +5. Track miles against the published STAR " +
            "and approach: up to +5 for flying close to it (shortcuts count), down to −5 for long vectors. Continuous descent " +
            "(no level-off over a minute below FL100) +2. Tight but legal spacing on final, within 1 NM of the minimum, +2. " +
            "Holding or orbiting with nobody ahead −1 per 2 min; more than $INSTRUCTION_BUDGET instructions to one aircraft −1 " +
            "each. Departures: out above FL100 +5, continuous climb +2. Separation loss −5, wake spacing −3, go-around −5, " +
            "leaving the sector −10 (a departure below FL100 −5), collision −100. Tower: a gap you give when asked +1, one you " +
            "don't −1; a release request unanswered for 2 minutes −1. The end card lists each aircraft and what " +
            "cost points, with what would have avoided it.",
        emptyList()),
    HelpSection("Coordinating with tower",
        "Tower owns the runways: it lands what you hand it and clears departures for take-off. Arrivals: deliver the spacing " +
            "before the handoff; tower can't fix it, and sends a follower around itself (and gives it back to you) rather than lose " +
            "separation. On a runway with arrivals and departures ({MIXED}), tower releases a departure only when it will be off " +
            "the runway before the next arrival is a mile out; when arrivals keep it waiting, it asks you for a gap (\"request 6 " +
            "miles behind …\"): slow or widen the one behind. Departures go without asking you, except where their SID crosses " +
            "your arrivals, or after you stop departures: then tower asks \"request release …\" and waits for your answer. The " +
            "TOWER panel lists the departures holding, what each waits for, and the gaps asked.",
        listOf(
            e("Release", "Release a departure", "Answer tower's release request: the departure's callsign, then REL ({DEP_CS} REL), or the REL button on the TOWER panel.", listOf("REL"),
                listOf("released")),
            e("NoRelease", "Hold a departure", "Not released: tower holds it at the runway and asks again later.", listOf("NREL"),
                listOf("not released", "hold for release")),
            e("StopDepartures", "Stop departures", "To tower, no callsign: TWR STOP, or the STOP DEPS button. Every departure then needs your release.", listOf("STOP"),
                listOf("tower, stop departures")),
            e("ResumeDepartures", "Resume departures", "To tower: TWR RESUME. Departures go without a release again.", listOf("RESUME"),
                listOf("tower, resume departures")),
        )),
    HelpSection("Departures",
        "In the departure position (or with departures on), aircraft taxi out and take off when the runway is free; they call " +
            "airborne on their SID. Climb them via the SID or to a level, and they leave the sector above FL100.",
        listOf(
            e("ClimbVia", "Climb via the SID", "Its lateral path and minimum altitudes, optionally to a level.", listOf("CVS", "CVS FL240"),
                listOf("climb via sid", "climb via sid to flight level 240")),
        )),
)

/** The page with the braces filled from [air]. */
fun helpSections(air: Airspace): List<HelpSection> {
    val vars = helpVars(air)
    fun fill(s: String) = Regex("\\{([A-Z0-9_]+)}").replace(s) { vars[it.groupValues[1]] ?: it.value }
    return HELP.map { sec ->
        HelpSection(sec.title, fill(sec.text), sec.entries.map { it.copy(what = fill(it.what), short = it.short.map(::fill), phrases = it.phrases.map(::fill)) })
    }
}

private fun helpVars(air: Airspace): Map<String, String> {
    val star = air.stars.first()
    val airline = air.def.airlines.first()
    val rwy = air.runway(star.runway)?.id ?: star.runway
    return mapOf(
        "CS_SPOKEN" to "${airline.telephony} 123",
        "FIX" to star.legs[1].fix.name, "FIX2" to star.legs[2].fix.name, "LAST" to star.legs.last().fix.name,
        "STAR" to star.name, "STAR_SPOKEN" to star.name.let { n -> "${n.substringBefore(' ').lowercase()} ${n[n.length - 2]} ${phonetic(n.last()).lowercase()} arrival" },
        "STAR_FIX" to star.entry.name, "STARS" to air.stars.joinToString(", ") { it.name },
        "DEP_CS" to "${airline.icao}123",
        "MIXED" to air.runways.filter { r -> r.active && r.departures && air.stars.any { it.runway == r.id } }.joinToString(", ") { it.id }.ifEmpty { "none at the moment" },
        "RWY" to rwy, "RWY_SPOKEN" to rwy.dropLast(1).map { DIGIT_WORDS[it - '0'] }.joinToString(" ") +
            when (rwy.last()) { 'L' -> " left"; 'R' -> " right"; 'C' -> " centre"; else -> " " + DIGIT_WORDS[rwy.last() - '0'] },
    )
}

private val DIGIT_WORDS = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine")
