plugins {
    id("net.neoforged.moddev") version "2.0.141"
}

version = rootProject.version
group = rootProject.group

base {
    archivesName = "vanilla-baseline"
}

neoForge {
    version = "21.1.61"

    runs {
        create("client") {
            client()
            gameDirectory = project.file("../organellium-neoforge/run")
        }
    }
}

dependencies {
}
