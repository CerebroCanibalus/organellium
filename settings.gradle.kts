pluginManagement {
    repositories {
        maven("https://maven.neoforged.net")
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.9.0"
}

rootProject.name = "organellium"
include("cytoplasm")
include("organellium-api")
include("organellium-engine")
include("organellium-neoforge")
include("vanilla-baseline")
include("vectors-baseline")
include("ferrumius")
