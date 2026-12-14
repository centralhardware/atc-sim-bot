package atc

private object Res

actual fun resourceText(path: String): String? = Res::class.java.getResource("/$path")?.readText()

actual fun nowMs(): Long = System.currentTimeMillis()
