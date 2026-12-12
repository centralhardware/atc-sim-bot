plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    id("com.google.cloud.tools.jib") version "3.5.4"
}

repositories { mavenCentral() }


dependencies {
    implementation("dev.inmo:tgbotapi:37.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.10.0")
    implementation("io.github.nsk90:kstatemachine:0.40.0")
    implementation("org.slf4j:slf4j-simple:2.0.17")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("passed", "skipped", "failed") }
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
        creationTime = "USE_CURRENT_TIMESTAMP"
    }
}
