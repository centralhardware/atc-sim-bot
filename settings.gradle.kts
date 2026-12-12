pluginManagement {
    repositories { gradlePluginPortal(); google(); mavenCentral() }
}

rootProject.name = "atc-sim-bot"

include("shared")
include("server")
include("web")
