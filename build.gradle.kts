plugins {
    kotlin("jvm") version "2.5.0" apply false
    kotlin("multiplatform") version "2.5.0" apply false
    kotlin("plugin.serialization") version "2.5.0" apply false
    kotlin("plugin.compose") version "2.5.0" apply false
    id("org.jetbrains.compose") version "1.13.0" apply false
    id("com.google.cloud.tools.jib") version "3.5.6" apply false
}

allprojects {
    repositories { maven("https://maven.centralhardware.me/public") }
}

extra["ktorVersion"] = "3.6.2"
