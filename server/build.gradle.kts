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
    implementation("io.ktor:ktor-server-websockets:$ktorVersion")
    implementation("io.ktor:ktor-server-compression:$ktorVersion")
    implementation("io.ktor:ktor-server-auto-head-response:$ktorVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.10.0")
    implementation("com.microsoft.onnxruntime:onnxruntime:1.32.0")
    implementation("io.github.nsk90:kstatemachine:0.40.0")
    implementation("org.slf4j:slf4j-simple:2.0.17")
    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-server-test-host:$ktorVersion")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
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

jib {
    from { image = "eclipse-temurin:25-jre" }
    to {
        val repo = System.getenv("GITHUB_REPOSITORY")?.lowercase() ?: "local/atc-sim-bot"
        image = "ghcr.io/$repo:latest"
        tags = setOf("sha-${System.getenv("GITHUB_SHA")?.take(7) ?: "dev"}")
    }
    container {
        mainClass = "atc.MainKt"
        ports = listOf("8080")
        creationTime = "USE_CURRENT_TIMESTAMP"
    }
}

// The Compose for Web bundle (wasmJs) is served from the jar under /static.
tasks.named<ProcessResources>("processResources") {
    from(project(":web").tasks.named("wasmJsBrowserDistribution")) { into("static"); exclude("**/*.map") }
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
