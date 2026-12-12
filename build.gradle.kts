plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    id("com.google.cloud.tools.jib") version "3.5.4"
}

repositories { mavenCentral() }

val ktorVersion = "3.6.0"

dependencies {
    implementation("io.ktor:ktor-client-cio:$ktorVersion")
    implementation("io.ktor:ktor-client-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")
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
