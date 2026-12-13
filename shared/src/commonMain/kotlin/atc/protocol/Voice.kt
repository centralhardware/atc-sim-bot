package atc.protocol

/** A pilot's synthetic voice: which of the available English voices, and a small pitch/rate variation. */
data class PilotVoice(val voiceSeed: Int, val pitch: Double, val rate: Double)

/** Stable per callsign (FNV-1a), so the same crew always sounds the same, across sessions and browsers. */
fun pilotVoice(callsign: String): PilotVoice {
    var h = 0x811c9dc5.toInt()
    for (ch in callsign.uppercase()) { h = h xor ch.code; h *= 0x01000193 }
    val u = h.toLong() and 0xffffffffL
    return PilotVoice(
        voiceSeed = (u % 9973).toInt(),
        pitch = 0.9 + ((u shr 8) % 26) / 100.0,   // 0.90..1.15
        rate = 1.05 + ((u shr 16) % 16) / 100.0,  // 1.05..1.20: pilots talk fast
    )
}
