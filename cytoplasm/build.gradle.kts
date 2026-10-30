plugins {
    id("java-library")
    id("maven-publish")
}

// [DELTA] — Cytoplasm: librería pública de infraestructura transversal.
// Conecta los "organelos" del mod (Cauce, IndirectDraw, Engine, profiling, telemetría).
// Lógica pura: NO depende de Minecraft/NeoForge/GL — testeable con JUnit/gametest.
// Nombre de organismo: el citoplasma es la sustancia que conecta y sostiene los organelos.

operator fun String.invoke(): String {
    return (rootProject.properties[this] as String?)!!
}

base {
    archivesName = "cytoplasm"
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

dependencies {
    // Sin NeoForge/Minecraft a propósito — lógica pura transversal.
    // fastutil para estructuras de datos eficientes (listas de latencias, mapas de handlers).
    implementation("it.unimi.dsi:fastutil:8.5.12")

    // Tests unitarios de lógica pura — no requieren mundo/MC (patrón validado F1).
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}

// Pública: cualquier mod (o proyecto futuro) puede consumirla vía maven local.
publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
            groupId = "team.visceral"
            artifactId = "cytoplasm"
            version = rootProject.version.toString()
        }
    }
    repositories {
        maven("file://${System.getenv("local_maven")}")
    }
}
