package atc

/** The data files, fetched by the client before the sim starts (path → text). */
object DataFiles {
    val texts = mutableMapOf<String, String>()
}

actual fun resourceText(path: String): String? = DataFiles.texts[path]

private fun dateNow(): Double = js("Date.now()")

actual fun nowMs(): Long = dateNow().toLong()
