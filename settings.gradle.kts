pluginManagement {
    repositories { maven("https://maven.centralhardware.me/public") }
}

rootProject.name = "atc-sim-bot"

include("shared")
include("server")
include("web")
