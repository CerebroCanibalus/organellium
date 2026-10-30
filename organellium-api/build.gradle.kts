plugins {
    id("java-library")
    id("maven-publish")
    id("net.neoforged.moddev") version "2.0.141"
}

operator fun String.invoke(): String {
    return (rootProject.properties[this] as String?)!!
}

base {
    archivesName = "organellium-api"
}

java {
    // [DELTA 2026-10-29] Toolchain JDK 25 (runtime); bytecode release 21 por compat.
toolchain.languageVersion = JavaLanguageVersion.of(21)
    withSourcesJar()
    withJavadocJar()
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
    options.release = 21
}

neoForge {
    version = "forge_version"()
}

// NeoForge/Minecraft is provided by the ModDevGradle plugin for compilation only.
// API consumers (mods) bring their own NeoForge runtime, so nothing is bundled.

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
        }
    }
    repositories {
        maven("file://${System.getenv("local_maven")}")
    }
}
