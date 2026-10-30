plugins {
    id("idea")
}

operator fun String.invoke(): String {
    return (rootProject.properties[this] as String?)!!
}

version = "mod_version"()
group = "maven_group"()

println("Organellium: $version")

allprojects {
    repositories {
        maven("https://libraries.minecraft.net")
        mavenCentral()
        maven("https://maven.tterrag.com/")
        maven("https://maven.blamejared.com")
        maven("https://api.modrinth.com/maven") {
            content {
                includeGroup("maven.modrinth")
            }
        }
        maven("https://cursemaven.com") {
            content {
                includeGroup("curse.maven")
            }
        }
        maven("https://maven.covers1624.net/")
    }
}

subprojects {
    apply(plugin = "java")

    version = rootProject.version
    group = rootProject.group

    configure<JavaPluginExtension> {
        // [DELTA 2026-10-29] Subida de toolchain a JDK 25 (runtime). Bytecode sigue en release 21
// por compatibilidad con NeoForge/Minecraft 1.21.1 (que esperan Java 21). El runtime JDK 25
// habilita Compact Object Headers (JEP 519) y Shenandoah Generational (JEP 521).
toolchain.languageVersion = JavaLanguageVersion.of(21)
    }

    tasks.withType<JavaCompile> {
        options.encoding = "UTF-8"
        options.release = 21
    }
}
