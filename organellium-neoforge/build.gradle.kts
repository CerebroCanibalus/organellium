plugins {
    id("java")
    id("net.neoforged.moddev") version "2.0.141"
    id("maven-publish")
}

operator fun String.invoke(): String {
    return (rootProject.properties[this] as String?)!!
}

base {
    archivesName = "archives_base_name"()
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(21)
    withSourcesJar()
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
    options.release = 21
}

sourceSets {
    main {
        java {
            srcDirs("src/gametest/java")
        }
    }
}

dependencies {
    implementation(project(":organellium-api"))
    implementation(project(":cytoplasm"))
    // Organellium Engine (F8): worldgen server-side. Lógica pura en subproyecto,
    // puente fino en impl/server/ (patrón Cytoplasm — el engine no importa NeoForge).
    implementation(project(":organellium-engine"))
}

neoForge {
    version = "forge_version"()

    validateAccessTransformers = true

    accessTransformers {
        from("src/main/resources/META-INF/accesstransformer.cfg")
    }

    if (rootProject.hasProperty("parchment_version")) {
        val parchment_info = rootProject.properties["parchment_version"].toString().split("-")
        parchment {
            minecraftVersion = parchment_info[1]
            mappingsVersion = parchment_info[0]
        }
    }

    mods {
        create("organellium") {
            sourceSet(sourceSets["main"])
            sourceSet(project(":organellium-api").sourceSets["main"])
            sourceSet(project(":cytoplasm").sourceSets["main"])
            sourceSet(project(":organellium-engine").sourceSets["main"])
        }
    }

    runs {
        create("client") {
            client()
            gameDirectory = project.file("run")
            // Memoria baja: dos instancias en paralelo (harness A/B). 1G heap por cliente.
            jvmArguments.add("-Xmx1G")
            // Benchmark harness: forzar ventana completa para renderizar píxeles reales.
            // Propiedades propagables por -D (benchmark.bat las pasa si se desea override).
            programArgument("--width=" + System.getProperty("organellium.window.width", "1920"))
            programArgument("--height=" + System.getProperty("organellium.window.height", "1080"))
            // Development flags: all experimental features are opt-in via -D to avoid
            // regressions in the default dev run.
            systemProperty("organellium.cauce.enabled", System.getProperty("organellium.cauce.enabled", "false"))
            systemProperty("organellium.cauce.use_snapshots", System.getProperty("organellium.cauce.use_snapshots", "false"))
            systemProperty("organellium.cauce.gametest", System.getProperty("organellium.cauce.gametest", "false"))
            systemProperty("organellium.render.thigl", System.getProperty("organellium.render.thigl", "false"))
            systemProperty("organellium.render.thigl.metrics", System.getProperty("organellium.render.thigl.metrics", "false"))
            systemProperty("organellium.render.indirect_draw", System.getProperty("organellium.render.indirect_draw", "true"))
            systemProperty("organellium.render.indirect_draw.metrics", System.getProperty("organellium.render.indirect_draw.metrics", "false"))
            systemProperty("organellium.render.indirect_draw.debug", System.getProperty("organellium.render.indirect_draw.debug", "false"))
            systemProperty("organellium.render.profiling", System.getProperty("organellium.render.profiling", "false"))
            systemProperty("organellium.render.profiling.intervalMs", System.getProperty("organellium.render.profiling.intervalMs", "5000"))
            // Benchmark harness (Fase 1): autopilot + FPS sampler, auto-armed when present.
            // providers.systemProperty() (NO System.getProperty): Gradle invalida el
            // configuration cache cuando la propiedad cambia entre invocaciones.
            systemProperty("organellium.benchmark", providers.systemProperty("organellium.benchmark").getOrElse(""))
            systemProperty("organellium.benchmark.seed", providers.systemProperty("organellium.benchmark.seed").getOrElse("1024"))
        }
        create("gameTestClient") {
            type = "client"
            systemProperty("organellium.enableGameTest", "true")
            programArgument("--gametest")
            ideName = "Run Game Tests (Client)"
        }
        create("gameTestCiClient") {
            type = "client"
            systemProperty("organellium.enableGameTest", "true")
            systemProperty("organellium.runAutomatedTests", "true")
            programArgument("--gametest")
            // Filtro opcional: -Porganellium.testPrefix=<prefix> corre solo los
            // tests cuyo nombre empiece por el prefijo (útil para validar un test
            // sin que los tests heredados frágiles aborten el batch).
            providers.gradleProperty("organellium.testPrefix").orNull?.let { prefix ->
                programArgument("--gameTestPrefix=$prefix")
            }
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
