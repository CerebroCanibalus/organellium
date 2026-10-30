plugins {
    id("java")
    id("net.neoforged.moddev") version "2.0.141"
    id("maven-publish")
}

operator fun String.invoke(): String {
    return (rootProject.properties[this] as String?)!!
}

base {
    archivesName = "ferrumius"
}

java {
    // [DELTA 2026-10-29] Toolchain JDK 25 (runtime); bytecode release 21 por compat.
toolchain.languageVersion = JavaLanguageVersion.of(21)
    withSourcesJar()
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
    options.release = 21
    // FFM API es preview en Java 21
    options.compilerArgs.add("--enable-preview")
}

tasks.withType<JavaExec> {
    jvmArgs("--enable-preview")
}

tasks.withType<Test> {
    jvmArgs("--enable-preview")
}

dependencies {
    implementation(project(":organellium-api"))
    implementation(project(":cytoplasm"))
    implementation(project(":organellium-engine"))

    // NeoForge dependencies - usar las que si existen en el Maven
    implementation("net.neoforged:neoforge:21.1.243")
    implementation("org.slf4j:slf4j-api:2.0.16")

    // Mixin dependencies
    implementation("org.spongepowered:mixin:0.8.5")
}

// Fase 0: buildRustLib task no existe todavia
// tasks.named("compileJava") {
//     dependsOn(":ferrumius-rust:buildRustLib")
// }
