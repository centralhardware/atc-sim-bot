import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
}

// the build id (git SHA in CI) compiled into both the server and the web client: a stale tab sees a mismatch
val buildId = providers.environmentVariable("GITHUB_SHA").orElse("dev")
val genBuildInfo by tasks.registering {
    val out = layout.buildDirectory.dir("generated/buildinfo")
    val id = buildId
    inputs.property("id", id)
    outputs.dir(out)
    doLast {
        val f = out.get().file("atc/protocol/BuildInfo.kt").asFile
        f.parentFile.mkdirs()
        f.writeText("package atc.protocol\n\n/** Generated: the git SHA this build came from (\"dev\" locally). */\nconst val BUILD_ID = \"${id.get()}\"\n")
    }
}

kotlin {
    jvm()
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs { browser { testTask { enabled = false } } }
    sourceSets {
        commonMain { kotlin.srcDir(genBuildInfo) }
        commonMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            api("io.github.nsk90:kstatemachine:0.40.0")
        }
        commonTest.dependencies { implementation(kotlin("test")) }
    }
}
