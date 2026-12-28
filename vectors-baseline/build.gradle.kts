plugins {
    id("net.neoforged.moddev") version "2.0.141"
}

version = rootProject.version
group = rootProject.group

base {
    archivesName = "vectors-baseline"
}

neoForge {
    version = "21.1.264"

    mods {
        create("vectorsbaseline") {
            sourceSet(sourceSets["main"])
        }
    }

    runs {
        create("client") {
            client()
            gameDirectory = project.file("run")
            jvmArguments.add("-Xmx1G")
            programArgument("--width=" + System.getProperty("vectorsbaseline.window.width", "1280"))
            programArgument("--height=" + System.getProperty("vectorsbaseline.window.height", "720"))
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