import java.util.zip.GZIPOutputStream
plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    id("com.google.cloud.tools.jib")
}

val ktorVersion = rootProject.extra["ktorVersion"] as String


dependencies {
    implementation(project(":shared"))
    implementation("io.ktor:ktor-server-netty:$ktorVersion")
    implementation("io.ktor:ktor-server-compression:$ktorVersion")
    implementation("io.ktor:ktor-server-auto-head-response:$ktorVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("com.microsoft.onnxruntime:onnxruntime:1.32.0")
    implementation("io.github.nsk90:kstatemachine:0.40.0")
    implementation("org.slf4j:slf4j-simple:2.0.17")
    // history schema migrations (ClickHouse is a community database: the plugin is built against Flyway 13.12)
    implementation("org.flywaydb:flyway-core:13.12.2")
    implementation("org.flywaydb:flyway-database-clickhouse:10.26.5")
    implementation("com.clickhouse:clickhouse-jdbc:0.11.3")
    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-server-test-host:$ktorVersion")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("org.testcontainers:testcontainers-clickhouse:2.0.5")
}

kotlin {
    compilerOptions { allWarningsAsErrors = true }
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// ---- pilot voices: espeak-ng (from the Piper release, GPL-3) and Piper ONNX voices, put in /opt/tts ----
val ttsDir = layout.buildDirectory.dir("tts-dist/opt/tts")
val piperRelease = "https://github.com/rhasspy/piper/releases/download/2023.11.14-2/piper_linux_x86_64.tar.gz"
// permissive licences only (see LICENSES.txt written below); alan (all rights reserved), ryan/lessac (non-commercial) left out
val ttsVoices = mapOf(
    "en_US-joe-medium" to "en/en_US/joe/medium (CC0)",
    "en_US-john-medium" to "en/en_US/john/medium (public domain)",
    "en_US-bryce-medium" to "en/en_US/bryce/medium (public domain)",
    "en_GB-northern_english_male-medium" to "en/en_GB/northern_english_male/medium (CC BY-SA 4.0)",
    "en_GB-alba-medium" to "en/en_GB/alba/medium (CC BY 4.0)",
    "en_GB-cori-medium" to "en/en_GB/cori/medium (CC BY 4.0)",
)
val ttsAssets = tasks.register("ttsAssets") {
    val out = ttsDir
    outputs.dir(out)
    inputs.property("voices", ttsVoices.keys.joinToString())
    doLast {
        val dir = out.get().asFile
        dir.mkdirs()
        fun run(vararg cmd: String, cwd: File = dir) {
            val p = ProcessBuilder(*cmd).directory(cwd).inheritIO().start()
            check(p.waitFor() == 0) { "failed: ${cmd.joinToString(" ")}" }
        }
        val tmp = temporaryDir
        if (!File(dir, "espeak-ng").exists()) {
            run("curl", "-sSfL", "-o", "piper.tgz", piperRelease, cwd = tmp)
            run("tar", "xzf", "piper.tgz", cwd = tmp)
            val p = File(tmp, "piper")
            File(p, "espeak-ng").copyTo(File(dir, "espeak-ng"), true)
            File(p, "libespeak-ng.so.1.52.0.1").copyTo(File(dir, "libespeak-ng.so.1"), true)
            // English is all we speak: drop the other languages' dictionaries
            File(p, "espeak-ng-data").copyRecursively(File(dir, "espeak-ng-data"), true)
            File(dir, "espeak-ng-data").listFiles { f -> f.name.endsWith("_dict") && f.name != "en_dict" }?.forEach { it.delete() }
        }
        val hf = "https://huggingface.co/rhasspy/piper-voices/resolve/main"
        for ((name, src) in ttsVoices) {
            val path = src.substringBefore(" ")
            if (!File(dir, "$name.onnx").exists()) run("curl", "-sSfL", "-o", "$name.onnx", "$hf/$path/$name.onnx")
            if (!File(dir, "$name.onnx.json").exists()) run("curl", "-sSfL", "-o", "$name.onnx.json", "$hf/$path/$name.onnx.json")
        }
        File(dir, "LICENSES.txt").writeText(
            "espeak-ng: GPL-3.0 (from $piperRelease)\nPiper voices from $hf:\n" +
                ttsVoices.entries.joinToString("\n") { "  ${it.key}: ${it.value}" } + "\n",
        )
    }
}

jib {
    from { image = "eclipse-temurin:25-jre" }
    extraDirectories {
        paths { path { setFrom(layout.buildDirectory.dir("tts-dist")); into = "/" } }
        permissions = mapOf("/opt/tts/espeak-ng" to "755")
    }
    to {
        val repo = System.getenv("GITHUB_REPOSITORY")?.lowercase() ?: "local/atc-sim-bot"
        // only the commit tag: CI moves "latest" (what Coolify runs) after the tests passed
        image = "ghcr.io/$repo:sha-${System.getenv("GITHUB_SHA")?.take(7) ?: "dev"}"
    }
    container {
        mainClass = "atc.MainKt"
        ports = listOf("8080")
        environment = mapOf("TTS_DIR" to "/opt/tts")
        creationTime = "USE_CURRENT_TIMESTAMP"
    }
}

// The Compose for Web bundle (wasmJs) is served from the jar under /static. Only with -PwebBundle=true (the image
// build): the optimised bundle takes minutes and no test needs it.
val webBundle = providers.gradleProperty("webBundle").map { it.toBoolean() }.getOrElse(false)
tasks.named<ProcessResources>("processResources") {
    inputs.property("webBundle", webBundle)
    if (webBundle) from(project(":web").tasks.named("wasmJsBrowserDistribution")) { into("static"); exclude("**/*.map") }
    // precompressed copies, served by staticResources' preCompressed(GZIP): the wasm shrinks to about a third
    val staticDir = destinationDir.resolve("static")
    doLast {
        staticDir.walkTopDown()
            .filter { it.isFile && it.extension in setOf("wasm", "js", "mjs", "html", "json") }
            .forEach { f ->
                GZIPOutputStream(f.resolveSibling(f.name + ".gz").outputStream()).use { out -> f.inputStream().use { it.copyTo(out) } }
            }
    }
}

tasks.named("jib") { dependsOn(ttsAssets) }
