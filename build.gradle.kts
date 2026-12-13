plugins {
    kotlin("jvm") version "2.4.21" apply false
    kotlin("multiplatform") version "2.4.21" apply false
    kotlin("plugin.serialization") version "2.4.21" apply false
    kotlin("plugin.compose") version "2.4.21" apply false
    id("org.jetbrains.compose") version "1.12.2" apply false
    id("com.google.cloud.tools.jib") version "3.5.6" apply false
}

allprojects {
    repositories { mavenCentral(); google() }
}

extra["ktorVersion"] = "3.6.2"
