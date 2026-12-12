package atc.protocol

/** Which data-block field a quick input edits. */
enum class Field { LEVEL, HEADING, SPEED }

/** Turns a quick-input value into a short-grammar instruction, or null if it is not a valid value. */
fun quickCommand(field: Field, input: String): String? {
    val v = input.trim().toIntOrNull() ?: return null
    return when (field) {
        // levels are typed in hundreds of feet, as the data block shows them: 120 → FL120, 50 → 5000 ft
        Field.LEVEL -> when (v) { in 110..450 -> "FL$v"; in 10..109 -> "A$v"; else -> null }
        Field.HEADING -> if (v in 1..360) "H" + v.toString().padStart(3, '0') else null
        Field.SPEED -> if (v in 120..350) "S$v" else null
    }
}
