plugins {
    id("net.neoforged.moddev") version "2.0.141"
}

version = rootProject.version
group = rootProject.group

base {
    archivesName = "vanilla-baseline"
}

repositories {
    // Modrinth Maven para Embeddium (baseline A/B: Organellium vs Embeddium).
    // Coordenada: maven.modrinth:sk9rgfiA:J7b96IEd = Embeddium 1.0.15+mc1.21.1 (2026-08-12).
    exclusiveContent {
        forRepository {
            maven {
                name = "Modrinth"
                url = uri("https://api.modrinth.com/maven")
            }
        }
        filter {
            includeGroup("maven.modrinth")
        }
    }
}

dependencies {
    // Embeddium 1.0.15 (upstream / "el papa") como renderer del baseline A/B.
    // runtimeOnly: FML lo detecta como mod en el classpath del runClient y carga sus mixins.
    // OJO: este subproyecto NO tiene Organellium - es el baseline con el renderer upstream.
    runtimeOnly("maven.modrinth:sk9rgfiA:J7b96IEd")
}

neoForge {
    version = "21.1.61"

    // CRITICAL: sin este bloque, ModDevGradle no asocia el sourceSet al modId del
    // neoforge.mods.toml; el @Mod NUNCA se procesa (el agente benchmark nunca arranca).
    // El mod aparece como resource pack en el log pero su codigo Java no se ejecuta.
    mods {
        create("vanillabaseline") {
            sourceSet(sourceSets["main"])
        }
    }

    runs {
        create("client") {
            client()
            gameDirectory = project.file("run")
            // Memoria baja: dos instancias en paralelo (harness A/B). 1G heap por cliente.
            jvmArguments.add("-Xmx1G")
            // Benchmark harness: forzar ventana completa para renderizar píxeles reales.
            programArgument("--width=" + System.getProperty("vanillabaseline.window.width", "1920"))
            programArgument("--height=" + System.getProperty("vanillabaseline.window.height", "1080"))
            // Benchmark agent is auto-armed via system properties when present.
            // providers.systemProperty() (NO System.getProperty): Gradle invalida el
            // configuration cache cuando la propiedad cambia entre invocaciones.
            systemProperty("vanillabaseline.benchmark", providers.systemProperty("vanillabaseline.benchmark").getOrElse(""))
            systemProperty("vanillabaseline.benchmark.seed", providers.systemProperty("vanillabaseline.benchmark.seed").getOrElse("1024"))
            systemProperty("vanillabaseline.benchmark.file", providers.systemProperty("vanillabaseline.benchmark.file").getOrElse("false"))
        }
    }
}

tasks.processResources {
    val modVersion: String = project.version.toString()

    inputs.property("version", modVersion)

    filesMatching(listOf("META-INF/neoforge.mods.toml")) {
        expand("version" to modVersion)
    }
}

// Alias para el dispatcher (organellium run --vanilla llama a :vanilla-baseline:runVanillaClient).
// Sin esto el modo --vanilla del dispatcher fallaba con "Task not found" (2026-08-24).
tasks.register("runVanillaClient") {
    group = "organellium"
    description = "Alias de runClient para el dispatcher A/B (baseline Embeddium)."
    dependsOn("runClient")
}