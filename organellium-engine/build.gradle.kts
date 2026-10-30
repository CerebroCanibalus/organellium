plugins {
    id("java-library")
    id("maven-publish")
}

// [DELTA] -- Organellium Engine (F8): worldgen server-side parallel.
// Logica pura: NO depende de Minecraft/NeoForge/GL -- testeable con JUnit/gametest.
// Patron validado con Cytoplasm y SectionRenderDataUnsafe (aprobado por el General 2026-08-12).
// El engine modela el DAG de ChunkStatus (12 fases 1.21.1) sobre TaskGraph de Cytoplasm
// y lo ejecuta con un pool de workers propio. El puente NeoForge vive en worldgen/.

operator fun String.invoke(): String {
    return (rootProject.properties[this] as String?)!!
}

base {
    archivesName = "organellium-engine"
}

java {
    // [DELTA 2026-10-29] Toolchain JDK 25 (runtime); bytecode release 21 por compat.
toolchain.languageVersion = JavaLanguageVersion.of(21)
    withSourcesJar()
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
    options.release = 21
    options.compilerArgs.addAll(listOf("--add-modules", "jdk.incubator.vector"))
}

dependencies {
    // Reutilizar SIEMPRE Cytoplasm: TaskGraph (DAG scheduler), ServerChunkMetrics (telemetria
    // por fase), LatencyTracker (percentiles), TickProfiler. NO reinventar (regla de oro).
    implementation(project(":cytoplasm"))

    // fastutil para estructuras de datos eficientes.
    implementation("it.unimi.dsi:fastutil:8.5.12")

    testImplementation(platform("org.junit:junit-bom:5.10.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("--add-modules", "jdk.incubator.vector")
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
            groupId = "team.visceral"
            artifactId = "organellium-engine"
            version = rootProject.version.toString()
        }
    }
    repositories {
        maven("file://${System.getenv("local_maven")}")
    }
}
