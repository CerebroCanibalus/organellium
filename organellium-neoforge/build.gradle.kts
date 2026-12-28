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
    // [DELTA 2026-10-29] Toolchain JDK 25 (runtime); bytecode release 21 por compat.
// El runtime JDK 25 habilita Compact Object Headers (JEP 519) y Shenandoah Generational (JEP 521).
toolchain.languageVersion = JavaLanguageVersion.of(21)
    withSourcesJar()
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
    options.release = 21
    // [DELTA 2026-10-29] `--enable-preview` SE QUEDA, y el toolchain vuelve a 21. Medido: el codigo
    // usa el FFM (`FerrumiusFFM`, `OreRustFFM`) y el FFM es PREVIEW en la API de 21, asi que sin este
    // flag javac da "Linker is a preview API and is disabled by default". Y con toolchain 25 el flag
    // es ILEGAL ("invalid source release 21 with --enable-preview"). Y aunque se compilara, el
    // bytecode preview de 21 no lo carga un JDK 25 (preview no es portable entre JDKs). Las tres
    // puertas llevan al mismo sitio: mientras se use FFM con release 21, el JDK es 21. (x_x)
    options.compilerArgs.add("--enable-preview")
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
    // Organellium Engine (F8): worldgen server-side. L??????????????????????????????????????????gica pura en subproyecto,
    // puente fino en worldgen/ (patr??????????????????????????????????????????n Cytoplasm ?????????????????????????????????????????????????????????????????????????????????? el engine no importa NeoForge).
    implementation(project(":organellium-engine"))
    // W-GPU (G1): bindings OpenCL para aceleraci??????????????????????????????????????????n worldgen. MISMA versi??????????????????????????????????????????n que MC.
    // NO necesita natives: bindea contra el OpenCL.dll del sistema (ICD loader del driver).
    implementation("org.lwjgl:lwjgl-opencl:3.3.3")
    // FASE 1 VULKAN: Flywheel backend SPI para el mixin de compat (vendor jar, LGPL del fork).
    compileOnly(files("libs/flywheel-neoforge-1.21.1-1.0.6.jar"))
    // FASE 1 VULKAN (2026-10-12): renderer Volcanic vendored (net/vulkanmod, LGPL-3.0).
    // lwjgl-vulkan/shaderc/vma - MISMA version 3.3.3 que la base LWJGL de NeoForge.
    // lwjgl-vulkan NO lleva natives en Windows: vulkan-1.dll es del sistema.
    implementation("org.lwjgl:lwjgl-vulkan:3.3.3")
    implementation("org.lwjgl:lwjgl-shaderc:3.3.3")
    implementation("org.lwjgl:lwjgl-vma:3.3.3")
    // [DELTA] 2026-12-03 (CRASH DEL PLAYTEST): ESTOS BINDINGS TIENEN QUE VIAJAR DENTRO DEL JAR.
    // NeoForge 1.21.1 NO trae lwjgl-vulkan/shaderc/vma en su version json (el `implementation` de
    // arriba solo los pone en el classpath de DEV). En produccion el cliente moria con
    // `NoClassDefFoundError: org/lwjgl/vulkan/VkBufferMemoryBarrier` al construir el mod
    // (AutomaticEventSubscriber escanea las firmas de los @EventBusSubscriber). JarJar los deja
    // como nested jars: FML los registra como gamelibrary y quedan en el classpath. Las natives
    // (.dll de shaderc/vma) NO van aqui: se descomprimen dentro del jar mas abajo (ver nota). (o_o)
    jarJar("org.lwjgl:lwjgl-vulkan:3.3.3")
    jarJar("org.lwjgl:lwjgl-shaderc:3.3.3")
    jarJar("org.lwjgl:lwjgl-vma:3.3.3")
    // [DELTA] (2026-12-18) **EL OPENCL TAMBIEN VIAJA EN EL JAR: SIN EL, EL WORLDGEN GPU CAE A CPU.**
    // MEDIDO en la partida real del General (18-12 19:06:07, con `organellium.gpu=on`):
    // `[W-GPU] inicializacion fallo, Tier 2 (CPU FastNoise) activo: java.lang.NoClassDefFoundError:
    // org/lwjgl/opencl/CL12` => la fase SURFACE se iba a CPU a 13-19 ms/chunk (56-70 % del total)
    // contra 0.02 ms con GPU (banco) y el pipeline de chunks se atascaba (vuelo 4222, p95 262 s).
    // El `implementation` de arriba solo lo pone en DEV; faltaba el mismo `jarJar` que los otros
    // tres bindings. No necesita natives (el OpenCL.dll del driver). (x_x)
    jarJar("org.lwjgl:lwjgl-opencl:3.3.3")
    // ModDevGradle: los runs usan legacyClasspath generado de additionalRuntimeClasspath
    // (NO hereda de runtimeClasspath). Sin esta l??????????????????????????????????????????nea, NoClassDefFoundError en runtime.
    // Declarada DESPU??????????????????????????????????????????????????????S del bloque neoForge: la configuraci??????????????????????????????????????????n la crea el plugin lazy.
}

// W-GPU G2: tests JUnit (gate bit-exacto ImprovedNoise GPU vs Java).
dependencies {
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // [DELTA] DepthEdgeAA: el test que compila los shaders con shaderc (mismo
    // compilador que PipelineFactory en runtime) necesita los natives en la JVM de
    // tests; sin ellos SPIRVUtils no puede inicializar. Solo Windows (mismo contrato
    // .bat del repo) - en otro OS el test se omite via Assumptions.
    testRuntimeOnly("org.lwjgl:lwjgl:3.3.3:natives-windows")
    testRuntimeOnly("org.lwjgl:lwjgl-shaderc:3.3.3:natives-windows")
}

// ModDevGradle no conecta las librerias de MC al test sourceSet por defecto:
// extender testCompileClasspath/testRuntimeClasspath desde main trae MC + NeoForge.
configurations.named("testCompileClasspath") {
    extendsFrom(configurations.compileClasspath.get())
}
configurations.named("testRuntimeClasspath") {
    extendsFrom(configurations.runtimeClasspath.get())
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // FFM API (Ferrumius) es preview en Java 21: las clases marcadas (minor=0xFFFF)
    // exigen este flag en runtime; sin el, UnsupportedClassVersionError al cargar.
    jvmArgs("--enable-preview")
    // GPU-R: el modo FP32 del compilador de DF debe ser REPRODUCIBLE desde el test.
    // Default = el del CODIGO (false): el modo fp64 es el que tiene contrato 1:1.
    // Reproducir la config del JUEGO (que hoy fuerza fp32 -- ver la nota del reforward):
    //   gradlew.bat :organellium-neoforge:test -Dorganellium.gpu.fp32=true --tests "*GpuReadbackParityTest*"
    systemProperty("organellium.gpu.fp32",
        System.getProperty("organellium.gpu.fp32", "false"))
    // [DELTA] (2026-10-22) El A/B de splines tambien desde el test (sin esto el flag muere en el
    // daemon y las DOS ramas corren con el default => medicion de humo).
    providers.systemProperty("organellium.gpu.splines").orNull
        ?.let { systemProperty("organellium.gpu.splines", it) }
    providers.systemProperty("organellium.gpu.colcache").orNull
        ?.let { systemProperty("organellium.gpu.colcache", it) }
    // [DELTA] (2026-10-26) La cola por hilo tambien desde el test: la puerta de paridad tiene que
    // poder correr CON el scratch por hilo (es donde vive el riesgo de carrera).
    providers.systemProperty("organellium.gpu.cola.hilo").orNull
        ?.let { systemProperty("organellium.gpu.cola.hilo", it) }
    // [DELTA] (2026-10-23) LOS FLAGS DEL KERNEL DEL CORAL, TAMBIEN AL TEST (medido: sin esto el `-D`
    // muere en el daemon y las DOS ramas corren con el default => A/B de humo).
    providers.systemProperty("organellium.coral.rinon.kernel").orNull
        ?.let { systemProperty("organellium.coral.rinon.kernel", it) }
    // [DELTA] (2026-11-03) EL CAMPO COMPARTIDO DE SUPERFICIES: sin estas dos lineas el `-D` muere
    // en el daemon y las DOS ramas del A/B corren el default (L9, otra vez). (x_x)
    providers.systemProperty("organellium.coral.tablero.campo").orNull
        ?.let { systemProperty("organellium.coral.tablero.campo", it) }
    providers.systemProperty("organellium.coral.tablero.campo.tope").orNull
        ?.let { systemProperty("organellium.coral.tablero.campo.tope", it) }
    // [DELTA] (2026-11-03) El campo de las 5 hojas y las escrituras sin bloqueo (zona TEST). (x_x)
    providers.systemProperty("organellium.coral.hojas.campo").orNull
        ?.let { systemProperty("organellium.coral.hojas.campo", it) }
    providers.systemProperty("organellium.coral.hojas.campo.tope").orNull
        ?.let { systemProperty("organellium.coral.hojas.campo.tope", it) }
    providers.systemProperty("organellium.gpu.escritura.async").orNull
        ?.let { systemProperty("organellium.gpu.escritura.async", it) }
    // [DELTA] (2026-11-03) La sumision unica (5 hojas + lote grueso de las faltantes). (x_x)
    providers.systemProperty("organellium.coral.sumision.unica").orNull
        ?.let { systemProperty("organellium.coral.sumision.unica", it) }
    // [DELTA] (2026-11-03) El tablero en la misma sumision que las hojas. (x_x)
    providers.systemProperty("organellium.coral.sumision.tablero").orNull
        ?.let { systemProperty("organellium.coral.sumision.tablero", it) }
    // [DELTA] (2026-11-03) La memo por punto del DFCL y el `restrict`: sin esto ningun test
    // puede medir el kernel, y es donde esta el muro. (o_O)
    providers.systemProperty("organellium.gpu.memo").orNull
        ?.let { systemProperty("organellium.gpu.memo", it) }
    providers.systemProperty("organellium.gpu.restrict").orNull
        ?.let { systemProperty("organellium.gpu.restrict", it) }
    // [DELTA] (2026-11-03) El layout de la memo del DFCL (transpuesta vs franja vs privada). (o_-)
    providers.systemProperty("organellium.gpu.memo.layout").orNull
        ?.let { systemProperty("organellium.gpu.memo.layout", it) }
    // [DELTA] (2026-11-03) T4: que partes del aligerado del arbol se aplican. (o_-)
    providers.systemProperty("organellium.gpu.aligerar").orNull
        ?.let { systemProperty("organellium.gpu.aligerar", it) }
    // [DELTA] (2026-11-03) La especializacion de la hoja (leaf_eval -> leaf_<i>). (o_-)
    providers.systemProperty("organellium.gpu.leaf.bake").orNull
        ?.let { systemProperty("organellium.gpu.leaf.bake", it) }
    providers.systemProperty("organellium.coral.rinon.kernel.fast").orNull
        ?.let { systemProperty("organellium.coral.rinon.kernel.fast", it) }
    providers.systemProperty("organellium.gpu.compat.force").orNull
        ?.let { systemProperty("organellium.gpu.compat.force", it) }
    providers.systemProperty("organellium.coral.celda.ms").orNull
        ?.let { systemProperty("organellium.coral.celda.ms", it) }
    providers.systemProperty("organellium.coral.sync").orNull
        ?.let { systemProperty("organellium.coral.sync", it) }
    providers.systemProperty("organellium.coral.lead.ms").orNull
        ?.let { systemProperty("organellium.coral.lead.ms", it) }
    // [DELTA] (2026-10-26) SONDA DE COLUMNA: vuelca campo/barba/mascara/bloque de una coordenada.
    providers.systemProperty("organellium.coral.sonda").orNull
        ?.let { systemProperty("organellium.coral.sonda", it) }
    // [DELTA] (2026-10-26) KILL-SWITCH del volcado empaquetado (A/B contra el bloque-a-bloque).
    providers.systemProperty("organellium.coral.volcar.empaquetado").orNull
        ?.let { systemProperty("organellium.coral.volcar.empaquetado", it) }
    // [DELTA] (2026-10-28) G2-bis: volcado POR SECCIONES del NOISE (OFF por defecto; con OFF el
    // camino es el de siempre). Ley L9: flag nuevo = AMBAS zonas, mismo commit, o el `-D` muere en
    // el daemon y las dos ramas corren el default.
    providers.systemProperty("organellium.noise.volcado").orNull
        ?.let { systemProperty("organellium.noise.volcado", it) }
    // La sonda del volcado: cuenta bloques y tiempo del tramo. NO usar en un A/B de tasa (L5).
    providers.systemProperty("organellium.noise.volcado.probe").orNull
        ?.let { systemProperty("organellium.noise.volcado.probe", it) }
    // [DELTA] (2026-10-26) BISECCION de la cadena del coral: reglas de superficie y barba.
    providers.systemProperty("organellium.coral.reglas").orNull
        ?.let { systemProperty("organellium.coral.reglas", it) }
    providers.systemProperty("organellium.coral.barba").orNull
        ?.let { systemProperty("organellium.coral.barba", it) }
    // [DELTA] (2026-10-26) Geometria del lattice y productor, tambien al TEST (misma auditoria de
    // huerfanos que en el bloque `runs`). o(?????????????????????o)
    providers.systemProperty("organellium.coral.cellW").orNull
        ?.let { systemProperty("organellium.coral.cellW", it) }
    providers.systemProperty("organellium.coral.cellH").orNull
        ?.let { systemProperty("organellium.coral.cellH", it) }
    providers.systemProperty("organellium.coral.productor").orNull
        ?.let { systemProperty("organellium.coral.productor", it) }
    // [DELTA] (2026-10-27) ADR-0019 PASEO al TEST (PaseoParityTest y familia lo leen; ley L9:
    // flag nuevo = ambas zonas, mismo commit).
    providers.systemProperty("organellium.paseo").orNull
        ?.let { systemProperty("organellium.paseo", it) }
    providers.systemProperty("organellium.paseo.promo").orNull
        ?.let { systemProperty("organellium.paseo.promo", it) }
    providers.systemProperty("organellium.paseo.objetivo").orNull
        ?.let { systemProperty("organellium.paseo.objetivo", it) }
    // [DELTA] (2026-10-27) ADR-0020 PASTOR al TEST (misma ley L9: flag nuevo = AMBAS zonas, mismo
    // commit). PuenteTest lee `pastor` y `pastor.objetivo` para probar el cero-efectos y la
    // resolucion por nombre; sin estas lineas el -D muere en el daemon y el test miente. (o_o)
    providers.systemProperty("organellium.pastor").orNull
        ?.let { systemProperty("organellium.pastor", it) }
    providers.systemProperty("organellium.pastor.hilos").orNull
        ?.let { systemProperty("organellium.pastor.hilos", it) }
    providers.systemProperty("organellium.pastor.ring").orNull
        ?.let { systemProperty("organellium.pastor.ring", it) }
    providers.systemProperty("organellium.pastor.objetivo").orNull
        ?.let { systemProperty("organellium.pastor.objetivo", it) }
    providers.systemProperty("organellium.pastor.radio").orNull
        ?.let { systemProperty("organellium.pastor.radio", it) }
    providers.systemProperty("organellium.pastor.reimpulso").orNull
        ?.let { systemProperty("organellium.pastor.reimpulso", it) }

    // ADR-0020 ESPECTADOR: calla la tarea de vanilla del chunk que el pastor conduce. (o_O)
    providers.systemProperty("organellium.pastor.espectador").orNull
        ?.let { systemProperty("organellium.pastor.espectador", it) }

    // ADR-0020 P5: producto del coral en NOISE (OFF por defecto). (o_O)
    providers.systemProperty("organellium.pastor.producto").orNull
        ?.let { systemProperty("organellium.pastor.producto", it) }

    // NOISE a GPU completo: sin producto se PARQUEA (no se ejecuta el cuerpo de CPU). (o_O)
    providers.systemProperty("organellium.pastor.producto.estricto").orNull
        ?.let { systemProperty("organellium.pastor.producto.estricto", it) }

    // ADR-0021 OLEADAS: scheduler por capas (barrera global). OFF por defecto. (o_O)
    providers.systemProperty("organellium.pastor.oleada").orNull
        ?.let { systemProperty("organellium.pastor.oleada", it) }

    // ADR-0021 v2 BOMBA: N drains sobre la tarea de vanilla (capas por centro). OFF. (o_O)
    providers.systemProperty("organellium.pastor.bomba").orNull
        ?.let { systemProperty("organellium.pastor.bomba", it) }
    providers.systemProperty("organellium.pastor.bomba.hilos").orNull
        ?.let { systemProperty("organellium.pastor.bomba.hilos", it) }

    // ADR-0021 v2 CAPA PARALELA (ley L16): despacho de las posiciones de UNA capa (radio de
    // escritura 0). OFF por defecto. (o_o)
    providers.systemProperty("organellium.pastor.bomba.capa").orNull
        ?.let { systemProperty("organellium.pastor.bomba.capa", it) }
    providers.systemProperty("organellium.pastor.bomba.capa.hilos").orNull
        ?.let { systemProperty("organellium.pastor.bomba.capa.hilos", it) }

    // [DELTA] (2026-10-28) STACK CANONICO GLOBAL (ley L18) - ESTA ENTRADA ES LA ZONA TEST.
    // Para el JVM DEL JUEGO va la de `runs { create("client") }` (buscar "STACK CANONICO" junto a
    // `cauce.enabled`): un `-D` reenviado solo aqui muere antes del cliente (medido 28/10,
    // `[Pregen] STACK modo=null`). Aqui se deja por los tests. (x_x)
    providers.systemProperty("organellium.stack").orNull?.let {
        systemProperty("organellium.stack", it)
    }

    // CARVERS/G1: enumeracion de cuevas en GPU (kernel carve.cl). OFF por defecto. (o_O)
    providers.systemProperty("organellium.gpu.carvers").orNull
        ?.let { systemProperty("organellium.gpu.carvers", it) }
    providers.systemProperty("organellium.gpu.carvers.ventana.us").orNull
        ?.let { systemProperty("organellium.gpu.carvers.ventana.us", it) }
    providers.systemProperty("organellium.gpu.carvers.tramos").orNull
        ?.let { systemProperty("organellium.gpu.carvers.tramos", it) }
    // ADR-0024 paso 2: aplicacion de carvers por resolutor (secciones) en vez de bloque a bloque.
    providers.systemProperty("organellium.gpu.carvers.resolutor").orNull
        ?.let { systemProperty("organellium.gpu.carvers.resolutor", it) }
    providers.systemProperty("organellium.gpu.carvers.resolutor.probe").orNull
        ?.let { systemProperty("organellium.gpu.carvers.resolutor.probe", it) }

    // ADR-0023 POLISOMA (GPU, sistema nuevo): plan de emision con CBRNG. Ribosoma (CPU) intacto.
    // Todo OFF: el mundo cambia respecto a vanilla cuando se enciende. (o_o)
    providers.systemProperty("organellium.polisoma").orNull
        ?.let { systemProperty("organellium.polisoma", it) }
    providers.systemProperty("organellium.polisoma.sonda").orNull
        ?.let { systemProperty("organellium.polisoma.sonda", it) }
    providers.systemProperty("organellium.polisoma.heightmap.par").orNull
        ?.let { systemProperty("organellium.polisoma.heightmap.par", it) }
    providers.systemProperty("organellium.polisoma.heightmap.hilos").orNull
        ?.let { systemProperty("organellium.polisoma.heightmap.hilos", it) }

    // ADR-0022/0024 LUZ G1: seeding de cielo en GPU (data-parallel puro). OFF por defecto.
    providers.systemProperty("organellium.gpu.luz.seeding").orNull
        ?.let { systemProperty("organellium.gpu.luz.seeding", it) }
    providers.systemProperty("organellium.gpu.luz.seeding.probe").orNull
        ?.let { systemProperty("organellium.gpu.luz.seeding.probe", it) }
    // [DELTA] (2026-10-26) R2-c1 al TEST tambien: la falsacion del gigante se corre primero
    // como test (umbral subido = que el optimizador de NVIDIA muera o no sobre 273 KB) y el
    // retry estable lo recoge. Misma trampa L9 si falta esta linea: el -D muere en el daemon.
    providers.systemProperty("organellium.gpu.build.opt.small").orNull
        ?.let { systemProperty("organellium.gpu.build.opt.small", it) }
    providers.systemProperty("organellium.gpu.build.opt.umbral").orNull
        ?.let { systemProperty("organellium.gpu.build.opt.umbral", it) }
    // [DELTA] (2026-10-26) S2-M2: el organo de biomas en el device (flag del kernel).
    providers.systemProperty("organellium.coral.biomas").orNull
        ?.let { systemProperty("organellium.coral.biomas", it) }
    // [DELTA] (2026-10-27) M3.5b: capacidad LRU de regiones de clima. Mismo patron orNull.
    providers.systemProperty("organellium.coral.biomas.regiones").orNull
        ?.let { systemProperty("organellium.coral.biomas.regiones", it) }
    // [DELTA] (2026-10-27) Brazo C1 del diagnostico S2: productor noop (el organo solo cede).
    providers.systemProperty("organellium.coral.biomas.productor").orNull
        ?.let { systemProperty("organellium.coral.biomas.productor", it) }
    // [DELTA] (2026-10-26) Volcado del fuente CL para comparar el arbol del JUEGO con el del TEST.
    providers.systemProperty("organellium.dfcl.dump").orNull
        ?.let { systemProperty("organellium.dfcl.dump", it) }
    // [DELTA] (2026-10-26) SONDEAS DE DIAGNOSTICO en el JUEGO NORMAL: sin esto el `-D` muere en
    // el daemon y las sondas (agua, rojo, bioma, centinela, muro, columna) no se encienden.
    providers.systemProperty("organellium.gpu.profiling").orNull
        ?.let { systemProperty("organellium.gpu.profiling", it) }
    // [DELTA] 2026-10-28 INSTRUMENTO DE PEAJES (`-Dorganellium.gpu.peajes=true`): buffers,
    // finish, esperas, lecturas y hitos por etapa, POR CELDA. Sin esta linea el -D muere en el
    // daemon y el brazo corre sin instrumento (landmine #15). (x_x)
    providers.systemProperty("organellium.gpu.peajes").orNull
        ?.let { systemProperty("organellium.gpu.peajes", it) }
    // [DELTA] 2026-10-28 ADR-0027 D1: cola de descarga. Sin esta linea el -D muere en el
    // daemon (L9) y el brazo corre el camino de siempre. (x_x)
    providers.systemProperty("organellium.gpu.descarga.async").orNull
        ?.let { systemProperty("organellium.gpu.descarga.async", it) }
    // [DELTA] 2026-10-28: quitar el clFinish redundante del camino de densidad (A/B).
    providers.systemProperty("organellium.gpu.df.finish").orNull
        ?.let { systemProperty("organellium.gpu.df.finish", it) }
    // [DELTA] 2026-10-28 ADR-0027 E3: lote de densidad en vuelo. (x_x)
    providers.systemProperty("organellium.gpu.lote.async").orNull
        ?.let { systemProperty("organellium.gpu.lote.async", it) }
    // [DELTA] (2026-11-01) Ruidos de columna en VRAM: la zona TEST la necesita el gate
    // `EnsamblarTablasVramTest` si algun dia se enciende por `-D` (L9: flag nuevo = las TRES
    // zonas, mismo commit). (o_-)
    providers.systemProperty("organellium.reglas.ruidos.vram").orNull
        ?.let { systemProperty("organellium.reglas.ruidos.vram", it) }
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = true
    }
}

// W-GPU (G1): lwjgl-opencl en el classpath de los runs. La configuraci??????????????????????????????????????????n
// 'additionalRuntimeClasspath' es creada por ModDevGradle al configurar runs,
// por eso se referencia aqu?????????????????????????????????????????? (lazy) y no en el bloque dependencies.
configurations.matching { it.name == "additionalRuntimeClasspath" }.configureEach {
    dependencies.add(project.dependencies.create("org.lwjgl:lwjgl-opencl:3.3.3"))
    dependencies.add(project.dependencies.create("org.lwjgl:lwjgl-vulkan:3.3.3"))
    dependencies.add(project.dependencies.create("org.lwjgl:lwjgl-shaderc:3.3.3"))
    dependencies.add(project.dependencies.create("org.lwjgl:lwjgl-vma:3.3.3"))
    dependencies.add(project.dependencies.create("org.lwjgl:lwjgl-shaderc:3.3.3:natives-windows"))
    dependencies.add(project.dependencies.create("org.lwjgl:lwjgl-vma:3.3.3:natives-windows"))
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
        // Ferrumius: segundo modId en el MISMO jar (modulo de organellium-neoforge).
        // Declarado aca para que el dev runtime lo descubra junto con organellium.
        create("ferrumius") {
            sourceSet(sourceSets["main"])
        }
    }

    runs {
        create("client") {
            client()
            // Ferrumius: clases FFM marcadas como preview (minor=0xFFFF) exigen el
            // flag en runtime; sin el, UnsupportedClassVersionError al cargar.
            jvmArguments.add("--enable-preview")
            // [DELTA] P7 (2026-10-20): EL DIRECTORIO DE JUEGO PUEDE CAMBIAR (-Dorg.gameDir=...).
        //
        // POR QUE: el directorio `run` es COMPARTIDO con el arn??????????????????????????????????????????s de worldgen (que escribe el
        // `benchmark-request.txt` ahi y arranca el pregen). Cuando el arn??????????????????????????????????????????s esta activo, un cliente
        // de la PRUEBA DE LUZ arranca el pregen y se cierra solo => la prueba de luz no se puede
        // hacer (medido el 2026-10-20: el cliente arranco, armo el pregen de radio 22 y salio; la
        // telemetria de luz salio de un mundo de pregen, sin emisores, y no probaba nada).
        // Con un directorio propio, la prueba de luz no se pisa con el arn??????????????????????????????????????????s.
        val orgGameDir = providers.systemProperty("org.gameDir").orNull
        gameDirectory = if (orgGameDir != null) project.file(orgGameDir) else project.file("run")
        // [DELTA] P7 (2026-10-20): EL MUNDO QUE SE CARGA AL ARRANCAR.
        //
        // POR QUE NO: el `--quickPlaySingleplayer` falla con un DIALOGO si el mundo no existe
        // ("Failed to Quick Play: Could not find world with the provided identifier") y ese dialogo
        // BLOQUEA el cliente: el `LightTestRunner` (que es quien abre o CREA el mundo) nunca llega a
        // correr (medido el 2026-10-20: el cliente se quedo en el error y no hizo nada).
        // Ahora el mundo lo abre/crea el `LightTestRunner` desde la pantalla de titulo.
        // providers.systemProperty("org.world").orNull?.let { w ->
        //     programArguments.add("--quickPlaySingleplayer")
        //     programArguments.add(w)
        // }
        // [DELTA] P7 (2026-10-20): REENVIO DE LAS PROPS DE LA PRUEBA DE LUZ.
        //
        // POR QUE: `JavaExec` NO hereda las system properties del daemon de Gradle (landmine
        // general del proyecto). Sin este reenvio, `-Dorg.world=...` y `-Dorg.lightScene=1` se
        // quedaban en el daemon => el `LightTestRunner` los leia VACIOS => `WORLD.isBlank()` =>
        // return temprano => el mundo NO se abria, la escena NO se montaba y no habia ni una sola
        // linea `[LightTest]` en el log (medido el 2026-10-20: 3 minutos de cliente sin hacer nada;
        // el log solo mostraba `JugadorEnLaCaja=(4,1,4)` de la corrida del arn??????????????????????????????????????????s de worldgen).
        //
        // PATRON: `orNull` (solo se reenvia lo que el usuario paso). El default vive en el codigo
        // (WORLD = "" / SCENE = false), asi que ac?????????????????????????????????????????? no se fuerza nada.
        providers.systemProperty("org.world").orNull?.let {
            systemProperty("org.world", it)
        }
        // [DELTA] (2026-10-29) F4: el banco de paisaje tiene que poder A/B el cull de computo. Sin
        // este reenvio el -D se queda en el daemon (L9) y los dos brazos corren el default: se
        // compararian dos capturas del MISMO camino y el resultado seria "identico" por construccion.
        providers.systemProperty("organellium.render.table").orNull?.let {
            systemProperty("organellium.render.table", it)
        }
        providers.systemProperty("organellium.render.table.cull").orNull?.let {
            systemProperty("organellium.render.table.cull", it)
        }
        providers.systemProperty("organellium.render.table.draw").orNull?.let {
            systemProperty("organellium.render.table.draw", it)
        }
        // [DELTA] (2026-10-29) F5: las tres puertas del cull de verdad (Hi-Z, LOD por distancia y la
        // sonda). Sin este reenvio, el brazo que las enciende corre el default apagado y la captura
        // sale igual que el otro brazo: "identicas" por construccion, que es el modo de fallo mas
        // caro de un A/B. (x_x)
        providers.systemProperty("organellium.render.table.occlusion").orNull?.let {
            systemProperty("organellium.render.table.occlusion", it)
        }
        providers.systemProperty("organellium.render.table.lod").orNull?.let {
            systemProperty("organellium.render.table.lod", it)
        }
        providers.systemProperty("organellium.render.table.cullstats").orNull?.let {
            systemProperty("organellium.render.table.cullstats", it)
        }
        // [DELTA] (2026-10-29) Sonda del coste de CPU del bucle de comandos: se mide en el BANCO con
        // la MISMA escena en los dos brazos, y sin este reenvio los dos correrian con la sonda
        // apagada y el log saldria vacio sin avisar (L9). (o_o)
        providers.systemProperty("organellium.render.drawstats").orNull?.let {
            systemProperty("organellium.render.drawstats", it)
        }
        // [DELTA] (2026-10-29) G3: el sort de translucidos en GPU se A/B en el banco. Sin este reenvio
        // el -D muere en el daemon (L9) y los dos brazos corren el camino de CPU: la comparacion seria
        // de dos capturas del MISMO camino, o sea "identicas" por construccion. (o_o)
        providers.systemProperty("organellium.render.translucent.sort.gpu").orNull?.let {
            systemProperty("organellium.render.translucent.sort.gpu", it)
        }
        providers.systemProperty("organellium.render.translucent.sort.verify").orNull?.let {
            systemProperty("organellium.render.translucent.sort.verify", it)
        }
        // [DELTA] (2026-10-30) LA NIEBLA (docs/plans/niebla-gpu.md). Los cuatro flags del motor y de
        // sus dials. Sin este reenvio el -D muere en el daemon (L9) y los dos brazos corren con el
        // default => el A/B seria de humo. (o_o)
        providers.systemProperty("organellium.fog.pas").orNull?.let {
            systemProperty("organellium.fog.pas", it)
        }
        providers.systemProperty("organellium.fog.sonda").orNull?.let {
            systemProperty("organellium.fog.sonda", it)
        }
        providers.systemProperty("organellium.fog.inicio").orNull?.let {
            systemProperty("organellium.fog.inicio", it)
        }
        providers.systemProperty("organellium.fog.altura").orNull?.let {
            systemProperty("organellium.fog.altura", it)
        }
        providers.systemProperty("organellium.fog.ominoso").orNull?.let {
            systemProperty("organellium.fog.ominoso", it)
        }
        // [DELTA] (2026-10-30) LA REFERENCIA DE LA CAIDA POR ALTURA (0 = el ojo, 1 = la capa) y el
        // MODO DE DEPURACION. MEDIDO 30-10: sin estos dos aqui, el -D moria en el daemon (L9) y los
        // DOS brazos del A/B corrieron el mismo look (las capturas salian identicas y el volcado
        // decia `debug=0.0`): el banco comparaba dos veces el MISMO camino.
        providers.systemProperty("organellium.fog.capa").orNull?.let {
            systemProperty("organellium.fog.capa", it)
        }
        providers.systemProperty("organellium.fog.debug").orNull?.let {
            systemProperty("organellium.fog.debug", it)
        }
        // [DELTA] (2026-10-30) N3-SIMPLE: LA LUZ QUE IRRADIA LA NIEBLA (la fuerza y su alcance).
        // Sin este reenvio el -D muere en el daemon (L9) => el A/B compara la niebla CON luz contra
        // la niebla CON luz y no dice nada. (o_o)
        providers.systemProperty("organellium.fog.luz").orNull?.let {
            systemProperty("organellium.fog.luz", it)
        }
        providers.systemProperty("organellium.fog.luz.alcance").orNull?.let {
            systemProperty("organellium.fog.luz.alcance", it)
        }
        // [DELTA] (2026-10-30) EL CAMINO POR EL GRAFO (la Fase B de docs/plans/frame-graph.md). Sin
        // este reenvio el -D muere en el daemon (L9) y los dos brazos del banco corren el MISMO
        // camino (el grafo nunca se mide). (o_o)
        providers.systemProperty("organellium.render.grafo").orNull?.let {
            systemProperty("organellium.render.grafo", it)
        }
        // [DELTA] (2026-10-31) LA SONDA DEL FRAME (docs/plans/multipass.md, escalon 0): publica
        // `[render] passes= anidados= cierres= copias= bytes=`. Sin este reenvio el -D muere en el
        // daemon (L9) y la medicion del frame no se puede hacer (la cuenta de copias y de passes
        // es el numero que decide si la Ruta B vale la pena). (o_o)
        providers.systemProperty("organellium.sonda.frame").orNull?.let {
            systemProperty("organellium.sonda.frame", it)
        }
        // [DELTA] (2026-10-31) LA NIEBLA CON MEZCLA (docs/plans/multipass.md, Ruta B): el pase no
        // lee el color del mundo y el hardware mezcla sobre el attachment => sin la COPIA de
        // pantalla completa del color. OFF por defecto (el camino viejo sigue siendo el defecto).
        // Sin este reenvio el -D muere en el daemon (L9) y el A/B compara dos veces el MISMO camino.
        providers.systemProperty("organellium.fog.blend").orNull?.let {
            systemProperty("organellium.fog.blend", it)
        }
        // [DELTA] (2026-11-01) EL PERFIL DEL CIELO (docs/plans/niebla-gpu.md 5b): el seno de la
        // elevacion al que el cielo queda limpio (0 = siempre niebla; 0,5 = limpio a ~30 grados).
        // Sin este reenvio el -D muere en el daemon (L9) y el A/B mide dos veces lo mismo.
        providers.systemProperty("organellium.fog.cielo").orNull?.let {
            systemProperty("organellium.fog.cielo", it)
        }
        // [DELTA] (2026-11-01) LAS DENSIDADES DE LAS CAPAS DE NIEBLA (docs/plans/niebla-gpu.md 5c,
        // fase 2): el modelo de Community Shaders (dos capas exponenciales con la integral
        // cerrada). 0 = el perfil viejo (el dial del A/B).
        providers.systemProperty("organellium.fog.densidad").orNull?.let {
            systemProperty("organellium.fog.densidad", it)
        }
        providers.systemProperty("organellium.fog.densidad2").orNull?.let {
            systemProperty("organellium.fog.densidad2", it)
        }
        // [DELTA] (2026-11-01) FASE 3: LA DISPERSION SOLAR (Henyey-Greenstein). 0 = apagada.
        providers.systemProperty("organellium.fog.sol").orNull?.let {
            systemProperty("organellium.fog.sol", it)
        }
        // [DELTA] (2026-10-31) LA PROFUNDIDAD EN SITIO (docs/plans/multipass.md, escalon 1b): el pase
        // de la niebla se dibuja en un render pass SIN el attachment de profundidad => samplea la
        // profundidad del mundo DIRECTAMENTE (sin la copia de pantalla completa). OFF por defecto.
        // Sin este reenvio el -D muere en el daemon (L9) y el A/B compara dos veces el MISMO camino.
        providers.systemProperty("organellium.fog.depthDirect").orNull?.let {
            systemProperty("organellium.fog.depthDirect", it)
        }
        // [DELTA] (2026-10-30, GOSPLAN A3) EL PASEADOR DE CELDAS: el que llena el almacen POR
        // DELANTE del jugador sin crear chunks (el reemplazo real de LodChunkLoader, que pedia
        // chunks a SURFACE y era el lag). APAGADO por defecto: mientras el LOD no lea el almacen,
        // producir celdas que nadie mira es gastar GPU para nada. (o_O)
        providers.systemProperty("organellium.paseador").orNull?.let {
            systemProperty("organellium.paseador", it)
        }
        providers.systemProperty("organellium.paseador.radio").orNull?.let {
            systemProperty("organellium.paseador.radio", it)
        }
        providers.systemProperty("organellium.paseador.lote").orNull?.let {
            systemProperty("organellium.paseador.lote", it)
        }
        providers.systemProperty("organellium.paseador.cada").orNull?.let {
            systemProperty("organellium.paseador.cada", it)
        }
        // [DELTA] (2026-11-14) EL ALCANCE DEL LOD EN BLOQUES (0 = lo deriva el presupuesto). Es la
        // perilla del "degradado por profundidad": con ella el alcance no lo decide la arena. (o_-)
        providers.systemProperty("organellium.light.ladder").orNull?.let {
            systemProperty("organellium.light.ladder", it)
        }
        // [DELTA] (2026-11-14) EL DIFUMINADO DEL COMPOSITO (la sombra suave): sin el reenvio el -D
        // muere en el daemon (L9) y el brazo OFF del A/B correria con el default. (o_-)
        providers.systemProperty("organellium.light.field.blur").orNull?.let {
            systemProperty("organellium.light.field.blur", it)
        }
        // [DELTA] MEMORIA (2026-12-12): el techo de mallas en cola (default 64 MB, medido).
        providers.systemProperty("organellium.chunks.budgetMB").orNull?.let {
            systemProperty("organellium.chunks.budgetMB", it)
        }
        providers.systemProperty("organellium.light.field.sleep").orNull?.let {
            systemProperty("organellium.light.field.sleep", it)
        }
        providers.systemProperty("organellium.light.far.bounceSettle").orNull?.let {
            systemProperty("organellium.light.far.bounceSettle", it)
        }
        // [DELTA] (2026-11-15) EL MODELO DE VOLUMEN (cuantos bloques emisores hacen DENSA una seccion).
        // FALTABA: se leia con `Integer.getInteger` y sin este reenvio el -D moria en el daemon (L9),
        // asi que el A/B del modelo de volumen habria corrido DOS VECES con el default (96). (o_-)
        providers.systemProperty("organellium.light.field.densos").orNull?.let {
            systemProperty("organellium.light.field.densos", it)
        }
        // [DELTA] (2026-11-15) LA TABLA DE PAGINAS DE LOS BRICKS (LUMINA DISPERSA, paso C1-b). OFF.
        // Es el interruptor del camino nuevo: encendido crea la textura del slot 11 y sube la tabla.
        // Sin este reenvio el brazo ON del A/B de `terreno` correria con el default (apagado) y los
        // dos brazos medirian lo mismo. (o_-)
        providers.systemProperty("organellium.light.brick.enabled").orNull?.let {
            systemProperty("organellium.light.brick.enabled", it)
        }
        providers.systemProperty("organellium.perfil").orNull?.let {
            systemProperty("organellium.perfil", it)
        }
        providers.systemProperty("organellium.perfil.tironMs").orNull?.let {
            systemProperty("organellium.perfil.tironMs", it)
        }
        providers.systemProperty("organellium.perfil.cadaMs").orNull?.let {
            systemProperty("organellium.perfil.cadaMs", it)
        }
        // [DELTA] LUMINA PERF (2026-12-21): detalle del pase de terreno (split de `terreno`, F1/G0). (o_-)
        providers.systemProperty("organellium.fases.detalle").orNull?.let {
            systemProperty("organellium.fases.detalle", it)
        }
            // [DELTA] CULLING 2.0 (2026-12-20): flags del subsistema de visibilidad (L9). (o_-)
            providers.systemProperty("organellium.cull.log").orNull?.let { systemProperty("organellium.cull.log", it) }
            providers.systemProperty("organellium.cull.cadaMs").orNull?.let { systemProperty("organellium.cull.cadaMs", it) }
            providers.systemProperty("organellium.cull.unknownOpen").orNull?.let { systemProperty("organellium.cull.unknownOpen", it) }
            providers.systemProperty("organellium.cull.directions.limit").orNull?.let { systemProperty("organellium.cull.directions.limit", it) }
            providers.systemProperty("organellium.cull.graph.async").orNull?.let { systemProperty("organellium.cull.graph.async", it) }
            providers.systemProperty("organellium.cull.graph.threads").orNull?.let { systemProperty("organellium.cull.graph.threads", it) }
            providers.systemProperty("organellium.cull.gpu").orNull?.let { systemProperty("organellium.cull.gpu", it) }
            providers.systemProperty("organellium.cull.hiz.perFrame").orNull?.let { systemProperty("organellium.cull.hiz.perFrame", it) }
            providers.systemProperty("organellium.cull.entities").orNull?.let { systemProperty("organellium.cull.entities", it) }
            providers.systemProperty("organellium.cull.be").orNull?.let { systemProperty("organellium.cull.be", it) }
            providers.systemProperty("organellium.cull.be.factor").orNull?.let { systemProperty("organellium.cull.be.factor", it) }
            providers.systemProperty("organellium.cull.shadows").orNull?.let { systemProperty("organellium.cull.shadows", it) }
            providers.systemProperty("organellium.cull.particles").orNull?.let { systemProperty("organellium.cull.particles", it) }
            providers.systemProperty("organellium.cull.particles.budget").orNull?.let { systemProperty("organellium.cull.particles.budget", it) }
            providers.systemProperty("organellium.cull.particles.simCap").orNull?.let { systemProperty("organellium.cull.particles.simCap", it) }
            providers.systemProperty("organellium.cull.shaderpack").orNull?.let { systemProperty("organellium.cull.shaderpack", it) }
        providers.systemProperty("organellium.cull.cpuOcclusion").orNull?.let { systemProperty("organellium.cull.cpuOcclusion", it) }

        // [DELTA] (2026-10-31) EL TAMANO DE LA ARENA DEL LOD, en MB. MEDIDO 31-10: con 16 MB el
        // anillo entero costaba el 172 % de la arena y el 75 % del LOD se quedaba SIN DIBUJAR (los
        // agujeros de la captura). Con 64 MB la arena paga el anillo y ademas el detalle fino. (o_O)
        providers.systemProperty("organellium.lod.arena.mb").orNull?.let {
            systemProperty("organellium.lod.arena.mb", it)
        }
        // [DELTA] (2026-10-31) LA COBERTURA MEDIDA Y LOS ARBOLES DEL ALMACEN. Van como reenvio
        // EXPLICITO (no en la lista de la 901) porque son los que usa el cliente de las capturas, y
        // runClient NO lee la lista del servidor: MEDIDO 31-10, el primer intento los puso en las
        // listas del server y de los gametests, y el cliente arranco con arbolesAlmacen=off y
        // cob=0 sin decir nada (landmine 45, otra vez, y ya van tres sitios distintos). (x_x)
        providers.systemProperty("organellium.lod.cull").orNull?.let {
            systemProperty("organellium.lod.cull", it)
        }
        providers.systemProperty("organellium.lod.cobertura.max").orNull?.let {
            systemProperty("organellium.lod.cobertura.max", it)
        }
        // [DELTA] (2026-10-31, D1) LA CAMARA DE LAS CAPTURAS, tambien aqui. `shot.altura` y
        // `shot.pitch` viven en la lista de "huerfanos", que NO es la de `runClient`: MEDIDO 31-10,
        // dos capturas con `-Dorganellium.shot.altura=40` y `=180` salieron IDENTICAS porque el
        // flag moria en el daemon y la camara se quedaba en el default (30/25). Sin la altura no se
        // puede juzgar el LOD desde el suelo, que es donde se ve la costura con los chunks. (x_x)
        providers.systemProperty("organellium.shot.altura").orNull?.let {
            systemProperty("organellium.shot.altura", it)
        }
        providers.systemProperty("organellium.shot.pitch").orNull?.let {
            systemProperty("organellium.shot.pitch", it)
        }
        // [DELTA] (2026-10-31) EL BANCO DE DANO DEL MUNDO. Sin estos reenvios el `-D` muere en el
        // daemon (L9) y la sonda sale con el default (apagada) sin decir nada: el banco "pasa" sin
        // haber mirado el mundo. Las tres zonas, por el mismo motivo. (o_o)
        providers.systemProperty("organellium.dano").orNull?.let {
            systemProperty("organellium.dano", it)
        }
        providers.systemProperty("organellium.dano.cada").orNull?.let {
            systemProperty("organellium.dano.cada", it)
        }
        providers.systemProperty("organellium.dano.lado").orNull?.let {
            systemProperty("organellium.dano.lado", it)
        }
        providers.systemProperty("organellium.dano.paso").orNull?.let {
            systemProperty("organellium.dano.paso", it)
        }
        // [DELTA] (2026-10-31) `benchmark.regen`: BORRA el mundo del banco y lo regenera. Es lo que
        // hace falta para el BRAZO VANILLA del banco de dano (el mundo tiene que generarlo vanilla,
        // no reusar los chunks que ya genero el coral). Sin este reenvio el -D muere en el daemon
        // (L9) y el brazo vanilla mide el mundo del coral: el banco "pasa" sin medir. (o_o)
        providers.systemProperty("organellium.benchmark.regen").orNull?.let {
            systemProperty("organellium.benchmark.regen", it)
        }
        // [DELTA] (2026-10-30) Nubes fuera en las capturas (`-Dorganellium.shot.sinNubes=true`).
        // Son losas blancas a y=192 que se confunden con geometria del LOD. (o_-)
        providers.systemProperty("organellium.shot.sinNubes").orNull?.let {
            systemProperty("organellium.shot.sinNubes", it)
        }
        providers.systemProperty("org.lightScene").orNull?.let {
            systemProperty("org.lightScene", it)
        }
            // Heap del game JVM. Default 4G. FIX 2026-09-19: con 1G (eleccion vieja
            // "dos instancias A/B en paralelo") el pregen se quedaba SIN heap:
            // medido heap=984/1024MB -> GC thrashing -> 1.5 chunks/s en vez de ~100.
            // El harness ahora corre secuencial, asi que no hace falta racionar.
            // Override: -Dorganellium.jvm.xmx=8G
            jvmArguments.add("-Xmx" + providers.systemProperty("organellium.jvm.xmx").getOrElse("4G"))
            // Gancho generico de JVM args (mismo patron que jvm.xmx). Ej real:
            // arrancar JFR para atribuir MSPT (campana F1.5, 2026-10-07):
            //   -Dorganellium.jvm.extra="-XX:StartFlightRecording=settings=profile,dumponexit=true"
            // providers.systemProperty: la configuration cache se invalida al cambiar.
            val jvmExtra = providers.systemProperty("organellium.jvm.extra").getOrElse("")
            if (jvmExtra.isNotBlank()) {
                jvmArguments.addAll(jvmExtra.trim().split(Regex("\\s+")))
            }
            // [DELTA] 2026-10-21 - MARCADOR DE CORRIDA del arnes A/B.
            // El JVM del juego (runClient) lo lanza el DAEMON de Gradle, no el cliente
            // `gradlew`: `taskkill /T /PID <gradlew>` NO lo mata => el cliente de la corrida
            // anterior sigue vivo durante la siguiente (CPU compartida + el
            // benchmark-request.txt compartido "comido" por el cliente rezagado).
            // El arnes mete este marcador UNICO en el cmdline del JVM y al terminar mata
            // SOLO esos PIDs (nunca un kill masivo de java).
            systemProperty("organellium.abrun",
                providers.systemProperty("organellium.abrun").orNull ?: "")
            // [DELTA] 2026-10-21 - Args de JVM extra del arnes A/B (JFR para la atribucion
            // de CPU por hilo). Va en su PROPIA propiedad porque `gradlew.bat` parte los
            // argumentos con espacios: un valor con espacios llegaria troceado.
            providers.systemProperty("organellium.jvm.jfr").orNull?.let {
                jvmArguments.addAll(it.trim().split(Regex("\\s+")))
            }
            // Benchmark harness: forzar ventana completa para renderizar p??????????????????????????????????????????xeles reales.
            // Propiedades propagables por -D (benchmark.bat las pasa si se desea override).
            programArgument("--width=" + System.getProperty("organellium.window.width", "1920"))
            programArgument("--height=" + System.getProperty("organellium.window.height", "1080"))
            // Development flags: all experimental features are opt-in via -D to avoid
            // regressions in the default dev run.
            systemProperty("organellium.cauce.enabled", System.getProperty("organellium.cauce.enabled", "false"))
            systemProperty("organellium.cauce.use_snapshots", System.getProperty("organellium.cauce.use_snapshots", "false"))
            systemProperty("organellium.cauce.gametest", System.getProperty("organellium.cauce.gametest", "false"))
            // [DELTA] (2026-10-28) STACK CANONICO (ley L18): una bandera enciende todas las capas
            // probadas; la aplica el MOD (`worldgen/StackCanonico`) en el constructor, asi que las
            // demas banderas NO necesitan entrada propia en esta lista blanca. Esta linea es la
            // UNICA imprescindible: sin ella el -D muere en el daemon y el A/B corre dos veces el
            // default (medido 28/10: `[Pregen] STACK modo=null` en ambos brazos). (^o^)
            systemProperty("organellium.stack", System.getProperty("organellium.stack", ""))
            // [DELTA] (2026-10-28) CAUCE-V: las 15 banderas del port a Vulkan. Sin esta lista
            // blanca el `-D` muere en el daemon y el A/B mide dos veces el default (L9: ya paso).
            // Todas default OFF menos `vk.log`. Detalle: docs/plans/cauce-vulkan-port.md ??6. (^o^)
            listOf(
                "organellium.cauce.vk.sync",
                "organellium.cauce.vk.sync.budgetMs",
                "organellium.cauce.vk.lanes",
                "organellium.cauce.vk.lanes.buildWorkers",
                "organellium.cauce.vk.lanes.sortWorkers",
                "organellium.cauce.vk.lanes.inflightFactor",
                "organellium.cauce.vk.snapshots",
                "organellium.cauce.vk.snapshots.ttlMs",
                "organellium.cauce.vk.snapshots.max",
                "organellium.cauce.vk.upload",
                "organellium.cauce.vk.upload.workers",
                "organellium.cauce.vk.upload.arenaMb",
                "organellium.cauce.vk.upload.joinMs",
                "organellium.cauce.vk.indirectCache",
                "organellium.cauce.vk.log",
            ).forEach { clave ->
                providers.systemProperty(clave).orNull?.let { systemProperty(clave, it) }
            }
            // [DELTA] (2026-10-28) F0-bis: CENSO de features por tipo. El harness de pregen corre
            // `runClient` (medido en organellium_ab.py:765), asi que la clave tiene que estar AQUI
            // y no solo en la zona TEST, o el `-D` muere antes del JVM del juego (L9). (^o^)
            providers.systemProperty("organellium.features.censo").orNull?.let {
                systemProperty("organellium.features.censo", it)
            }
            // [DELTA] (2026-10-28) S2/arboles: censo de I/O del WorldGenRegion. Mismo motivo. (o_-)
            providers.systemProperty("organellium.features.iocenso").orNull?.let {
                systemProperty("organellium.features.iocenso", it)
            }
            // [DELTA] (2026-11-12) SOMBRA DE LAS MENAS (Fase 1 de ADR-0023): el oraculo corre al lado
            // de vanilla y se comparan las escrituras. DIAGNOSTICO: solo la zona de `runClient` (el
            // banco de pregen), que es donde se mide. (o_-)
            providers.systemProperty("organellium.menas.sombra").orNull?.let {
                systemProperty("organellium.menas.sombra", it)
            }
            // [DELTA] (2026-11-12) BISECT de la sombra (`place` | `doplace`). Sin esta linea el -D
            // muere en el daemon y el brazo corre el modo por defecto: landmine 9 en estado puro. (x_x)
            providers.systemProperty("organellium.menas.sombra.modo").orNull?.let {
                systemProperty("organellium.menas.sombra.modo", it)
            }
            // [DELTA] (2026-11-13) Sonda del PLAN POR PASO: comprueba que el indice de
            // `setFeatureSeed` indexa la lista del bioma. Diagnostico. (o_o)
            providers.systemProperty("organellium.menas.plan.sonda").orNull?.let {
                systemProperty("organellium.menas.plan.sonda", it)
            }
            // [DELTA] (2026-11-13) EL DESPACHADOR UNICO de las menas: un hilo posee la cola y
            // fusiona los encargos de todos los workers en UNA sumision al driver. Sin esto, 8
            // hilos pagando el cerrojo de proceso del ICD se serializan (medido: 3,2x). (o_-)
            providers.systemProperty("organellium.menas.despacho").orNull?.let {
                systemProperty("organellium.menas.despacho", it)
            }
            // [DELTA] (2026-11-13) El camino GPU completo de las menas: reparto en `place` HEAD y
            // vaciado por feature. INSTRUMENTO del veredicto. (o_-)
            providers.systemProperty("organellium.menas.gpu").orNull?.let {
                systemProperty("organellium.menas.gpu", it)
            }
            // [DELTA] (2026-11-13) EXPERIMENTO: una entrega por chunk en vez de una por feature.
            // Es la prueba de que el coste esta en el numero de esperas. (o_o)
            providers.systemProperty("organellium.menas.porChunk").orNull?.let {
                systemProperty("organellium.menas.porChunk", it)
            }
            // [DELTA] (2026-10-28) PRODUCTO DE LECTURAS: memo de getBlockState por region.
            // Medido: 17 M resoluciones de chunk para 10,8 M lecturas (1,57 por lectura). (o_-)
            providers.systemProperty("organellium.features.chunkmemo").orNull?.let {
                systemProperty("organellium.features.chunkmemo", it)
            }
            // [DELTA] (2026-10-28) CAPTURA de bloques (A0 del plan de arboles): con la bandera
            // apagada el mixin NI SE APLICA, que es como debe ser una sonda de la ruta caliente. (o_-)
            providers.systemProperty("organellium.features.captura").orNull?.let {
                systemProperty("organellium.features.captura", it)
            }
            // [DELTA] (2026-10-28) ARBOLES A GPU (C): interceptar TreeFeature y servir el lote.
            providers.systemProperty("organellium.arboles.gpu").orNull?.let {
                systemProperty("organellium.arboles.gpu", it)
            }
            // [DELTA] (2026-11-07) La forma "graciosa" de los arboles de LENIN (ver
            // `ArbolGenerador.FORMA_LOCA`). (o_-)
            providers.systemProperty("organellium.arboles.forma.loca").orNull?.let {
                systemProperty("organellium.arboles.forma.loca", it)
            }
            // [DELTA] (2026-10-28) Pase plano de starts por area (estructuras).
            providers.systemProperty("organellium.estructuras.producto.plano").orNull?.let { systemProperty("organellium.estructuras.producto.plano", it) }
            providers.systemProperty("organellium.estructuras.gpu.refs").orNull?.let { systemProperty("organellium.estructuras.gpu.refs", it) }
            providers.systemProperty("organellium.carvers.gpu.celda").orNull?.let { systemProperty("organellium.carvers.gpu.celda", it) }
            providers.systemProperty("organellium.polisoma.sonda").orNull?.let { systemProperty("organellium.polisoma.sonda", it) }
            providers.systemProperty("organellium.features.monsterroom.anticorrelacion").orNull?.let { systemProperty("organellium.features.monsterroom.anticorrelacion", it) }
            providers.systemProperty("organellium.features.censo.top").orNull?.let { systemProperty("organellium.features.censo.top", it) }
            providers.systemProperty("organellium.piramide.features.starts").orNull?.let { systemProperty("organellium.piramide.features.starts", it) }
            providers.systemProperty("organellium.estructuras.producto.hilos").orNull?.let { systemProperty("organellium.estructuras.producto.hilos", it) }
            providers.systemProperty("organellium.estructuras.refs.sombra").orNull?.let { systemProperty("organellium.estructuras.refs.sombra", it) }
            providers.systemProperty("organellium.piramide.ss8").orNull?.let { systemProperty("organellium.piramide.ss8", it) }
            providers.systemProperty("organellium.estructuras.producto.radio").orNull?.let { systemProperty("organellium.estructuras.producto.radio", it) }

            // [DELTA] (2026-10-28) Arboles: camino del hilo de copia, techo por arbol y perillas del pool.
            providers.systemProperty("organellium.arboles.copia").orNull?.let { systemProperty("organellium.arboles.copia", it) }
            // [DELTA] (2026-11-13) AT-1: un arbol no soportado ABORTABA el lote del chunk
            // entero (lote.roto), asi que en biomas mixtos los robles del mismo chunk caian a
            // vanilla y los ya apuntados se recalculaban en CPU. Con esto se salta SOLO ese
            // arbol y el resto sigue por GPU. Default OFF = comportamiento de hoy. (o_-)
            providers.systemProperty("organellium.arboles.saltarNoSoportados").orNull?.let {
                systemProperty("organellium.arboles.saltarNoSoportados", it)
            }
            providers.systemProperty("organellium.arboles.maxPorArbol").orNull?.let { systemProperty("organellium.arboles.maxPorArbol", it) }
            providers.systemProperty("organellium.copia.hilos").orNull?.let { systemProperty("organellium.copia.hilos", it) }
            providers.systemProperty("organellium.copia.cola").orNull?.let { systemProperty("organellium.copia.cola", it) }
            providers.systemProperty("organellium.copia.prioridad").orNull?.let { systemProperty("organellium.copia.prioridad", it) }
            providers.systemProperty("organellium.copia.espera").orNull?.let { systemProperty("organellium.copia.espera", it) }

            // [DELTA] (2026-10-28) PRODUCTO DE ALTURA: 256 alturas por (chunk, tipo), un dueno.
            providers.systemProperty("organellium.features.alturaproducto").orNull?.let {
                systemProperty("organellium.features.alturaproducto", it)
            }
            // [DELTA] (2026-10-28) LA PIRAMIDE: `false` quita el candado `SS @ 8` de los 6 steps.
            // Default `true` (vanilla exacto). Es un experimento con puerta, no un cambio. (x_x)
            providers.systemProperty("organellium.piramide.ss8").orNull?.let {
                systemProperty("organellium.piramide.ss8", it)
            }
            // [DELTA] (2026-10-28) El Blender de CARVERS pide 8 vecinos para un no-op en mundo
            // nuevo. `true` = si el vecino no esta, se sigue sin mascara de blending. (o_-)
            providers.systemProperty("organellium.piramide.blender.opcional").orNull?.let {
                systemProperty("organellium.piramide.blender.opcional", it)
            }
            // [DELTA] (2026-10-28) El bucle +-8 de applyCarvers: el bioma del vecino sale de su
            // POSICION, asi que el chunk solo aportaba el memo. Resultado identico, sin 289 chunks.
            providers.systemProperty("organellium.piramide.carvers.bioma").orNull?.let {
                systemProperty("organellium.piramide.carvers.bioma", it)
            }
            // [DELTA] (2026-10-28) El ANCHO del pool de fases. Se dimensiono a 2 porque
            // `parallelism` era 1,0-1,9... que era el SINTOMA del candado. Sin candado, esa
            // justificacion caduca y hay que re-medirlo. (x_x)
            providers.systemProperty("organellium.threading.pool").orNull?.let {
                systemProperty("organellium.threading.pool", it)
            }
            // [DELTA] (2026-10-28) El working set del productor. El default 8 se dimensiono con el
            // candado puesto (frente de ola = pocas celdas). SIN candado el working set se multiplica
            // y la propia nota del productor dice que 48 es lo que lo cubre (16 daba 4x de thrash). (x_x)
            providers.systemProperty("organellium.gpu.region.cache").orNull?.let {
                systemProperty("organellium.gpu.region.cache", it)
            }
            // [DELTA] (2026-10-28) FEATURES pide el SS de cada chunk REFERENCIADO via StructureManager.
            // Se sirve del indice (mismo patron que SR). Default OFF. (o_-)
            providers.systemProperty("organellium.piramide.features.starts").orNull?.let {
                systemProperty("organellium.piramide.features.starts", it)
            }
            // [DELTA] (2026-10-28) S2 FEATURES: las banderas que el A/B necesita EN EL JVM DEL JUEGO.
            // Estan en la zona TEST del kts, pero el harness lanza `runClient` (organellium_ab.py:765)
            // y alli solo llega lo de este bloque: sin esto el A/B mide dos veces el default (L9,
            // ya costo el veredicto de carvers). Todas default OFF; `orNull` respeta el default del
            // codigo cuando no se pasa nada. (x_x)
            listOf(
                "organellium.polisoma",
                "organellium.polisoma.sonda",
                "organellium.ribosome.planner",
                "organellium.ribosome.placeloop",
                "organellium.ribosome.regionio",
                "organellium.ribosome.ore",
                "organellium.ribosome.stats",
                // [TERRITORIO B] CARVERS POR CELDA (3 claves declaradas por el agente B, rama
                // feat/carvers-gpu). Sin ellas el `-D` muere y el gate de CARVERS mide humo. (x_x)
                "organellium.carvers.gpu.celda",
                "organellium.carvers.gpu.celda.cache",
                "organellium.carvers.gpu.celda.cola",
                // [TERRITORIO A] ESTRUCTURAS (9 claves declaradas por el agente A, rama
                // feat/estructuras-gpu). Sin esto el `-D` muere y el gate del 74 % mide humo. (x_x)
                "organellium.estructuras.plantillas.vram",
                "organellium.estructuras.gpu.start",
                "organellium.estructuras.paridad",
                "organellium.estructuras.paridad.radio",
                "organellium.estructuras.gpu.refs",
                "organellium.estructuras.refs.probe",
                // [DELTA] (2026-10-28) El contrato nuevo: cubrir el hueco en sombra en vez de
                // declinar. Obligatorio con piramide.ss8=false; sin el, declinar MATA (medido). (x_x)
                "organellium.estructuras.refs.sombra",
                "organellium.estructuras.celda",
                "organellium.estructuras.halo",
                "organellium.estructuras.indice.max",
            ).forEach { clave ->
                providers.systemProperty(clave).orNull?.let { systemProperty(clave, it) }
            }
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
            // F8.3b: activaci??????????????????????????????????????????n del autopilot v??????????????????????????????????????????a request file (-Dorganellium.benchmark.file=true,
            // benchmark.bat la pasa). Sin esta l??????????????????????????????????????????nea el -D quedaba en el daemon de Gradle y
            // el Boolean.getBoolean() del BenchmarkAutoPilot era siempre false -> el cliente
            // se quedaba en el men?????????????????????????????????????????? (bug encontrado en la validaci??????????????????????????????????????????n 2026-08-14).
            systemProperty("organellium.benchmark.file", providers.systemProperty("organellium.benchmark.file").getOrElse("false"))
    // [DELTA] Lenin F0.2: sonda de atascos del hilo server. OJO el patron: se reenvia SOLO si
    // el usuario lo paso (orNull), NO se fuerza un default aca -- el default vive en el codigo
    // (ChunkJamProbe.ENABLED) y pisarlo desde Gradle es exactamente el bug sistemico de flags.
    providers.systemProperty("organellium.chunkjam.enabled").orNull?.let {
        systemProperty("organellium.chunkjam.enabled", it)
    }
    providers.systemProperty("organellium.chunkjam.thresholdMs").orNull?.let {
        systemProperty("organellium.chunkjam.thresholdMs", it)
    }
    // [DELTA] 2026-10-20: SONDA SERVER-SIDE del pipeline de chunks (request -> FULL) + WATCHDOG
    // de atasco (el server thread bloqueado esperando un chunk). Mismo patron orNull: el default
    // vive en el codigo (ServerChunkPipeline / ServerStallWatchdog).
    providers.systemProperty("organellium.probe.pipeline").orNull?.let {
        systemProperty("organellium.probe.pipeline", it)
    }
    providers.systemProperty("organellium.watchdog.enabled").orNull?.let {
        systemProperty("organellium.watchdog.enabled", it)
    }
    providers.systemProperty("organellium.watchdog.thresholdMs").orNull?.let {
        systemProperty("organellium.watchdog.thresholdMs", it)
    }
    providers.systemProperty("organellium.watchdog.periodMs").orNull?.let {
        systemProperty("organellium.watchdog.periodMs", it)
    }
    // [DELTA] TRANSPARENCIA EN VULKAN (2026-10-22): el analizador NONE/STATIC/DYNAMIC y su
    // instrumento (`stats` cuenta builds por nivel, APAGADO por defecto). Mismo patron orNull:
    // el default vive en el CODIGO (TranslucentSortVulkan.ANALYZER = true) y forzarlo desde
    // Gradle seria el bug sistemico de flags. Sin estas lineas el -D muere en el daemon.
    providers.systemProperty("organellium.render.translucency.analyzer").orNull?.let {
        systemProperty("organellium.render.translucency.analyzer", it)
    }
    providers.systemProperty("organellium.render.translucency.stats").orNull?.let {
        systemProperty("organellium.render.translucency.stats", it)
    }
    // [DELTA] PANTALLA DE CARGA VISCERAL (2026-10-22): kill-switch de la escena (vasos, celulas y el
    // electro de la barra). Mismo patron orNull: el default vive en el CODIGO
    // (SplashVisceral.ENABLED = true); forzarlo desde Gradle pisaria el default. (o_o)
    providers.systemProperty("organellium.render.loading.visceral").orNull?.let {
        systemProperty("organellium.render.loading.visceral", it)
    }
    // [DELTA] CORAL + CORAZON (2026-10-21): EL ENGANCHE Y SUS GATES. Mismo patron orNull: el
    // default vive en el CODIGO (OrganelliumCoralEnganche.ACTIVO = false, OrganelliumPoolUnico
    // .UN_POOL = false, CorazonListos.RUTA_CRITICA = false) y forzarlo desde Gradle seria el
    // bug sistemico de flags. Sin esta linea el `-D` muere en el daemon de Gradle (medido:
    // la primera corrida del smoke se quedo sin el flag y el enganche no se activo).
    listOf(
        "organellium.coral.enabled",
        "organellium.gpu.g3c",
        "organellium.gpu.coralgate",
        "organellium.gpu.puntosPorHilo",
        "organellium.gpu.region.prewarm",
        "organellium.gpu.region.inflight",
        "organellium.gpu.region.lookahead",
        "organellium.corazon.poolUnico",
        "organellium.corazon.rutaCritica",
        "organellium.corazon.rondas",
        "organellium.corazon.valvula",
        "organellium.valvula.base",
        "organellium.coral.rinon.kernel",
        "organellium.coral.rinon.kernel.fast",
        // [DELTA] (2026-11-03) El campo compartido de superficies (zona RUNS). (x_x)
        "organellium.coral.tablero.campo",
        "organellium.coral.tablero.campo.tope",
        // [DELTA] (2026-11-03) El campo de las 5 hojas del acuifero y las escrituras sin bloqueo.
        // Sin estas lineas el -D muere en el daemon y el A/B compara el default dos veces (L9).
        "organellium.coral.hojas.campo",
        "organellium.coral.hojas.campo.tope",
        "organellium.gpu.escritura.async",
        // [DELTA] (2026-11-03) La sumision unica (5 hojas + lote grueso de las faltantes).
        "organellium.coral.sumision.unica",
        // [DELTA] (2026-11-03) El tablero en la misma sumision que las hojas.
        "organellium.coral.sumision.tablero",
        "organellium.gpu.compat.force",
        "organellium.coral.celda.ms",
        "organellium.coral.sync",
        "organellium.coral.lead.ms",
        "organellium.coral.alarma.ms",
        "organellium.gpu.profiling",
        // [DELTA] 2026-10-28 Instrumento de peajes (buffers/finish/esperas por celda). Zona RUNS:
        // sin esta entrada el -D no llega al juego (L9). (x_x)
        "organellium.gpu.peajes",
        // [DELTA] 2026-10-28 ADR-0027 D1: cola de descarga (zona RUNS). (x_x)
        "organellium.gpu.descarga.async",
        // [DELTA] 2026-10-28: quitar el clFinish redundante del camino de densidad (A/B). (x_x)
        "organellium.gpu.df.finish",
        // [DELTA] 2026-10-28 ADR-0027 E3: lote de densidad en vuelo (zona RUNS). (x_x)
        "organellium.gpu.lote.async",
        // [DELTA] (2026-11-01) Los ruidos de columna se quedan en VRAM (quita `esperaRuidosCol`,
        // 19 ms/celda). Requiere `lote.async`. Sin esta linea el -D muere en el daemon (L9). (o_-)
        "organellium.reglas.ruidos.vram",
        "organellium.gpu.bgqueue",
        "organellium.gpu.cola.hilo",
        "organellium.coral.batch.direct",
        "organellium.coral.batch.coarse",
        "organellium.coral.lote.celda",
        "organellium.coral.lattice.linea",
        "organellium.coral.lattice.espera.ms",
        "organellium.coral.motor.demanda",
        "organellium.coral.motor.espera.ms",
        "organellium.coral.motor.fallos",
        "organellium.coral.rejilla.gpu",
        "organellium.coral.ensamble.gpu",
        "organellium.coral.unaCola",
        "organellium.coral.preaviso",
        "organellium.coral.preaviso.max",
        "organellium.coral.celda.lado",
        "organellium.coral.pipeline",
        "organellium.coral.sondas",
        // [DELTA] (2026-10-26) La memoria del programa de reglas. Sin esta linea el `-D` muere en
        // el daemon y el A/B compara dos veces el default: es LA MISMA trampa que invalido los
        // dos A/B del productor (landmine #15). o(?????????????????????o)
        "organellium.coral.reglas.cache",
        "organellium.corazon.latido",
        "organellium.corazon.espera",
        "organellium.corazon.prioridad",
        "organellium.gpu.dispatch.prioridad",
        // [DELTA] (2026-10-26) R2-c1: optimizar los arboles dfcl CHICOS (censo `tabla`:
        // rejilla+ruidos = 58 % del cubo). Sin esta linea el -D muere en el daemon (L9). (o_O)
        "organellium.gpu.build.opt.small",
        "organellium.coral.biomas",
        "organellium.gpu.build.opt.umbral",
        // [DELTA] (2026-10-27) C1/C2 del diagnostico S2: los DOS knobs nuevos del organo. La
        // primera corrida C1 fue INVALIDA por esta falta exacta (los reenvies del bloque TEST no
        // valen para runClient - landmine #15 en acto: el "productor=noop" murio en el daemon y
        // el A/B comparo el organo vivo dos veces). La evidencia exigida ahora: linea
        // "PRODUCTOR NOOP" + servidos=0 en el brazo que lo lleve. (u_u)
        "organellium.coral.biomas.productor",
        "organellium.coral.biomas.regiones"
    ).forEach { clave ->
        providers.systemProperty(clave).orNull?.let { systemProperty(clave, it) }
    }
    // [DELTA] (2026-10-30, G0) LA ATRIBUCION POR METODO del worldgen (`[g0]`). Sin esta lista
    // blanca el `-D` muere en el daemon (L9) y los dos brazos del banco salen `g0=off`: se
    // concluiria que ningun metodo cuesta nada. Es la TRAMPA que invalido los dos A/B del
    // productor, otra vez. (x_x)
    listOf(
        "organellium.g0",
        "organellium.g0.cada"
    ).forEach { clave ->
        providers.systemProperty(clave).orNull?.let { systemProperty(clave, it) }
    }
    // [DELTA] (2026-10-26) LOS HUERFANOS: flags que el codigo LEE y que esta lista NO reenviaba.
    // Salieron de una auditoria (grep de getInteger/getBoolean/getProperty en src/main/java contra
    // las claves de este fichero): 23 claves en el codigo sin reenvio, o sea `--config-a
    // "-Dorganellium.X=1"` se quedaba en el daemon y el juego corria con el DEFAULT. Consecuencia
    // medida: los dos A/B del PRODUCTOR del ledger compararon **dos veces la misma configuracion**
    // (el flag nunca llego) y su "+17,4 %" es variacion entre corridas, no el productor.
    // La unica excluida de la auditoria es `organellium.cauce.lane.` (prefijo dinamico). (????_????)
    listOf(
        "organellium.coral.cellW",
        "organellium.coral.cellH",
        "organellium.coral.productor",
        "organellium.coral.fp32",
        "organellium.coral.gpu.residente",
        "organellium.coral.rinon.precargar",
        "organellium.coral.ruidosGpu",
        "organellium.coral.volcar.skipAir",
        "organellium.coral.volcar.uniformes",
        "organellium.corazon.porRonda",
        "organellium.dfcl.trace",
        "organellium.gpu.batchAxis",
        "organellium.gpu.batchMaxSize",
        "organellium.gpu.dispatch",
        "organellium.gpu.maxPreflight",
        "organellium.gpu.region.onda",
        "organellium.gpu.sonda.agua",
        "organellium.gpu.sonda.censo",
        "organellium.gpu.sonda.campo",
        "organellium.gpu.sonda.frontera",
        "organellium.light.box.step",
        "organellium.light.cache",
        "organellium.light.emitterColorLog",
        "organellium.lod.desde",
        "organellium.biomas.corona",
        "organellium.biomas.dither",
        "organellium.biomas.franja",
        // [DELTA] (2026-10-29) Sonda del reparto del dither: cuantas columnas tienen vecino y
        // cuantas tienen MASCARA distinta. Sin ella, "el dither funciona" seria una opinion.
        // (mu_mu)
        "organellium.biomas.sonda",
        "organellium.oceanos.profundidad",
        "organellium.oceanos.transicion",
        "organellium.shot.altura",
        "organellium.shot.pitch",
        "organellium.render.translucency.stats.period",
        "organellium.sondas",
        "organellium.update.check"
    ).forEach { clave ->
        providers.systemProperty(clave).orNull?.let { systemProperty(clave, it) }
    }
    // [DELTA] FASE W (2026-10-17): pase plano de STRUCTURE_STARTS. Mismo patron orNull:
    // el default vive en el codigo (FastStructureStartsPass.ENABLED) y pisarlo desde
    // Gradle seria el bug sistemico de flags.
    providers.systemProperty("organellium.fastss.enabled").orNull?.let {
        systemProperty("organellium.fastss.enabled", it)
    }
    // [DELTA] FASE W v2 (2026-10-17): frente barato (EMPTY->SS->SR->BIOMES->NOISE). Mismo patron
    // orNull: el default vive en el codigo (CheapFrontPass.ENABLED).
    providers.systemProperty("organellium.front.enabled").orNull?.let {
        systemProperty("organellium.front.enabled", it)
    }
    // [DELTA] FASE W v4 (2026-10-17): etapas puras SINCRONAS (BIOMES inline en vez de supplyAsync).
    // Mismo patron orNull: el default vive en el codigo (MixinNoiseBasedChunkGeneratorSync.ENABLED).
    providers.systemProperty("organellium.syncbiomes.enabled").orNull?.let {
        systemProperty("organellium.syncbiomes.enabled", it)
    }
    // [DELTA] G0 (2026-10-17): memoiza `NoiseChunk.cachedClimateSampler` (el mapAll x6 se
    // reconstruia 3.8 veces por chunk = 43% del paso BIOMES, medido). Mismo patron orNull: el
    // default vive en el codigo (NoiseChunkSamplerCacheMixin.ENABLED).
    providers.systemProperty("organellium.sampler.memo").orNull?.let {
        systemProperty("organellium.sampler.memo", it)
    }
    // [DELTA] STEPWORK (2026-10-17): timers de TRABAJO por paso (NOISE/SURFACE/CARVERS) en el hilo
    // que los corre. Reemplaza la pared de fase, que es ciega a las fases async (NOISE = 0.049ms
    // cuando su trabajo es invisible ahi). Default OFF en el codigo.
    providers.systemProperty("organellium.stepwork").orNull?.let {
        systemProperty("organellium.stepwork", it)
    }
    // [DELTA] Breakdown de la creacion del NoiseChunk (2026-10-17): cronometra el mapAll del ctor.
    providers.systemProperty("organellium.stepwork.c").orNull?.let {
        systemProperty("organellium.stepwork.c", it)
    }
    // [DELTA] Modo de medicion del fill (2026-10-17): none|write|eval|iter (un solo par por bloque).
    providers.systemProperty("organellium.stepwork.fill").orNull?.let {
        systemProperty("organellium.stepwork.fill", it)
    }
    // [DELTA] Trabajo real de SURFACE (2026-10-17): total por chunk + getBiome por columna.
    providers.systemProperty("organellium.stepwork.surface").orNull?.let {
        systemProperty("organellium.stepwork.surface", it)
    }
    // [DELTA] Espacio de entradas del arbol de reglas (2026-10-17): tuplas distintas por chunk.
    providers.systemProperty("organellium.stepwork.surface.tuples").orNull?.let {
        systemProperty("organellium.stepwork.surface.tuples", it)
    }
    // [DELTA] G3 (2026-10-17): modo verificacion del memo (compara el sampler memoizado contra el
    // fresco, en vivo). Necesario porque `compare-parity.ps1` tiene 62% de ruido en su CONTROL.
    providers.systemProperty("organellium.sampler.memo.verify").orNull?.let {
        systemProperty("organellium.sampler.memo.verify", it)
    }
    // [DELTA] D2 vetas (noche 2026-10-18): filler de VETAS de ruido (`OreVeinifier`). `veinYGate`
    // es kill-switch con default TRUE en el CODIGO (el early-out por rango Y es BIT-EXACTO) y
    // `probe` es la sonda de atribucion del ~29% del fill sin dueno (default FALSE en el codigo).
    // Mismo patron orNull: los defaults viven en el codigo (OreVeinFillerGate/OreVeinProbe) y
    // forzarlos desde Gradle seria el bug sistemico de flags.
    providers.systemProperty("organellium.ores.veinYGate").orNull?.let {
        systemProperty("organellium.ores.veinYGate", it)
    }
    providers.systemProperty("organellium.ores.probe").orNull?.let {
        systemProperty("organellium.ores.probe", it)
    }
    // [DELTA] L7 (noche 2026-10-18): luz diferida en pregen (kill-switch `?`, default TRUE en el
    // gate Y en el codigo). Con esto el A/B puede comparar "luz en el camino critico" vs "diferida"
    // sin tocar el resto del stack. Mismo patron orNull.
    providers.systemProperty("organellium.light.deferPregen").orNull?.let {
        systemProperty("organellium.light.deferPregen", it)
    }
    // [DELTA] L1+L2 (noche 2026-10-18): disciplina de drenaje del motor de luz (kill-switch `?`,
    // default TRUE). L2 saca el BFS del hilo del sorter (correccion de carrera); L1 auto-kickea el
    // mailbox al terminar cada lote en vez de esperar al tick. Mismo patron orNull.
    providers.systemProperty("organellium.light.drain").orNull?.let {
        systemProperty("organellium.light.drain", it)
    }
    // [DELTA] L1 (2026-10-19): sombreado direccional de MODELOS/entidades (default FALSE en el codigo).
    // Mismo patron orNull: el default vive en el codigo y forzarlo desde Gradle seria el bug de flags.
    providers.systemProperty("organellium.render.entityShading").orNull?.let {
        systemProperty("organellium.render.entityShading", it)
    }
    // [DELTA] L4 (2026-10-19): luz dinamica render-only (la fuente en la mano). Default FALSE.
    providers.systemProperty("organellium.render.dynamicLight").orNull?.let {
        systemProperty("organellium.render.dynamicLight", it)
    }
    // [DELTA] L4 (2026-10-19): item que se pone en la MANO en el modo captura, para que la luz
    // dinamica tenga fuente y sea VERIFICABLE en una foto. Sin este reforward el -D se queda en el
    // daemon de Gradle y el comando no se envia (landmine del proyecto: JavaExec no hereda props).
    providers.systemProperty("organellium.shot.hand").orNull?.let {
        systemProperty("organellium.shot.hand", it)
    }
    // [DELTA] 2026-10-19: comando de particulas del modo captura (verificacion del shader de particula).
    providers.systemProperty("organellium.shot.particles").orNull?.let {
        systemProperty("organellium.shot.particles", it)
    }
    // [DELTA] L2b (2026-10-19): ganancia de la luz dinamica. Perilla de brillo FUERA del build: la
    // iteracion visual cuesta una corrida por captura, asi que ajustarla por -D es lo que permite
    // calibrarla sin recompilar.
    providers.systemProperty("organellium.render.dynamicLight.gain").orNull?.let {
        systemProperty("organellium.render.dynamicLight.gain", it)
    }

    // [DELTA] L1/L3 (2026-10-19): luz por FASES (docs/plans/luz-fases.md). Mismo patron orNull: los
    // defaults viven en el CODIGO (VoxelOccupancy.ENABLED, VoxelOccupancyProbe.PROBE,
    // DynLightSource.ENTITY_SOURCES) y forzarlos desde Gradle seria exactamente el bug de flags --
    // el gate con default opuesto al codigo. Sin este bloque el -D se queda en Gradle y el juego corre
    // con el default: un A/B de eso mide dos veces lo mismo.
    providers.systemProperty("organellium.light.occupancy").orNull?.let {
        systemProperty("organellium.light.occupancy", it)
    }
    providers.systemProperty("organellium.light.occupancy.probe").orNull?.let {
        systemProperty("organellium.light.occupancy.probe", it)
    }
    providers.systemProperty("organellium.light.occupancy.budget").orNull?.let {
        systemProperty("organellium.light.occupancy.budget", it)
    }
    providers.systemProperty("organellium.light.occupancy.slotsPerFrame").orNull?.let {
        systemProperty("organellium.light.occupancy.slotsPerFrame", it)
    }
    providers.systemProperty("organellium.light.entitySources").orNull?.let {
        systemProperty("organellium.light.entitySources", it)
    }
    providers.systemProperty("organellium.light.shadow").orNull?.let {
        systemProperty("organellium.light.shadow", it)
    }
    providers.systemProperty("organellium.light.lightmap").orNull?.let {
        systemProperty("organellium.light.lightmap", it)
    }
    providers.systemProperty("organellium.light.lightmap.blockWeight").orNull?.let {
        systemProperty("organellium.light.lightmap.blockWeight", it)
    }
    providers.systemProperty("organellium.light.lightmap.skyWeight").orNull?.let {
        systemProperty("organellium.light.lightmap.skyWeight", it)
    }
    providers.systemProperty("organellium.light.lightmap.gammaBlock").orNull?.let {
        systemProperty("organellium.light.lightmap.gammaBlock", it)
    }
    providers.systemProperty("organellium.light.lightmap.gammaSky").orNull?.let {
        systemProperty("organellium.light.lightmap.gammaSky", it)
    }
    providers.systemProperty("organellium.light.lightmap.ambient").orNull?.let {
        systemProperty("organellium.light.lightmap.ambient", it)
    }
    providers.systemProperty("organellium.light.lightmap.max").orNull?.let {
        systemProperty("organellium.light.lightmap.max", it)
    }
    // [DELTA] C1 (2026-10-19): el campo de irradiancia. Kill-switch `?` (default TRUE) => `orNull`
    // para no pisar el default que vive en el CODIGO (el bug de los 23 flags).
    providers.systemProperty("organellium.light.field").orNull?.let {
        systemProperty("organellium.light.field", it)
    }
    providers.systemProperty("organellium.light.field.probe").orNull?.let {
        systemProperty("organellium.light.field.probe", it)
    }
    providers.systemProperty("organellium.light.field.sample").orNull?.let {
        systemProperty("organellium.light.field.sample", it)
    }
    // [DELTA] P7 (2026-10-20): la oclusion ESTRICTA (el A/B de la fuga de luz: con ella, un muro de
    // un bloque tapa siempre, como en vanilla, donde la luz no se propaga en diagonal).
    providers.systemProperty("organellium.light.field.strictOcclusion").orNull?.let {
        systemProperty("organellium.light.field.strictOcclusion", it)
    }
    // [DELTA] C3 (2026-10-19): alcance del campo y cuantas secciones sucias se hornean por frame.
    // Los dos con `orNull`: el default vive en el CODIGO (sigue el radio del jugador / 8).
    providers.systemProperty("organellium.light.field.range").orNull?.let {
        systemProperty("organellium.light.field.range", it)
    }
    providers.systemProperty("organellium.light.field.bakesPerFrame").orNull?.let {
        systemProperty("organellium.light.field.bakesPerFrame", it)
    }
    // [DELTA] C2-fix: modo debug del campo (pinta su luz cruda). Instrumento, default OFF.
    providers.systemProperty("organellium.light.field.debug").orNull?.let {
        systemProperty("organellium.light.field.debug", it)
    }
    // [DELTA] F0 (2026-10-19): el halo de la columna que SALE (ver `OrganelliumField.RING_TRAILING`).
    // Kill-switch `?` (default TRUE): con `false` solo se re-hornea la columna que entra (32-64
    // secciones) => mas rapido, pero la sonda [FieldProbe] puede dar DESAJUSTES. Con `orNull` (el
    // default vive en el CODIGO).
    providers.systemProperty("organellium.light.field.ring.trailing").orNull?.let {
        systemProperty("organellium.light.field.ring.trailing", it)
    }
    // [DELTA] LUMINA PERF (2026-12-21): el atlas de ESQUINAS (default OFF; un -D fuera de esta
    // lista blanca muere en el daemon de Gradle y el A/B corre dos veces el mismo brazo - L9).
    providers.systemProperty("organellium.light.field.corner").orNull?.let {
        systemProperty("organellium.light.field.corner", it)
    }
    // [DELTA] LUMINA PERF (2026-12-21): distancia de vista > 32 (ver DistanciaVista/VistaServidor).
    providers.systemProperty("organellium.render.distancia").orNull?.let {
        systemProperty("organellium.render.distancia", it)
    }
    // [DELTA] MERMA (2026-12-22): degradador geometrico dinamico (misma lista blanca, L9). (o_-)
    providers.systemProperty("organellium.merma").orNull?.let {
        systemProperty("organellium.merma", it)
    }
    providers.systemProperty("organellium.merma.cerca").orNull?.let {
        systemProperty("organellium.merma.cerca", it)
    }
    // [DELTA] MERMA (2026-12-22): F3 lee chunks guardados de disco (default ON; OFF para foto natural). (o_-)
    providers.systemProperty("organellium.merma.guardado").orNull?.let {
        systemProperty("organellium.merma.guardado", it)
    }
    // [DELTA] MERMA (2026-12-22): interruptor de instrumento para la meta 2 (dibujo ON/OFF). (o_-)
    providers.systemProperty("organellium.merma.dibujar").orNull?.let {
        systemProperty("organellium.merma.dibujar", it)
    }
    // [DELTA] MERMA (2026-12-22): emisores de los chunks cargados (luz en la costura). (o_-)
    providers.systemProperty("organellium.merma.luzCerca").orNull?.let {
        systemProperty("organellium.merma.luzCerca", it)
    }
    // [DELTA] MERMA (2026-12-22): crossfade entre bandas (control ON/OFF). (o_-)
    providers.systemProperty("organellium.merma.fade").orNull?.let {
        systemProperty("organellium.merma.fade", it)
    }
    // [DELTA] MERMA (2026-12-23): atlas 1x1 promedio por sprite del lejano (control ON/OFF). (o_-)
    providers.systemProperty("organellium.merma.atlasProm").orNull?.let {
        systemProperty("organellium.merma.atlasProm", it)
    }
    // [DELTA] MERMA (2026-12-23): fundido radial del anillo cercano sobre terreno real. (o_-)
    providers.systemProperty("organellium.merma.fundidoCerca").orNull?.let {
        systemProperty("organellium.merma.fundidoCerca", it)
    }
    // [DELTA] MERMA (2026-12-23): fundido de altura en el borde de la foto del anillo (marco). (o_-)
    providers.systemProperty("organellium.merma.fundidoFoto").orNull?.let {
        systemProperty("organellium.merma.fundidoFoto", it)
    }
    // [DELTA] MERMA (2026-12-23): costura exacta con finalDensity cacheado (control ON/OFF). (o_-)
    providers.systemProperty("organellium.merma.costuraExacta").orNull?.let {
        systemProperty("organellium.merma.costuraExacta", it)
    }
    // [DELTA] MERMA (2026-12-23): emisores del anillo desde LUMINA (`SectionEmitters`). (o_-)
    providers.systemProperty("organellium.merma.luzLumina").orNull?.let {
        systemProperty("organellium.merma.luzLumina", it)
    }
    // [DELTA] MERMA (2026-12-24): aparicion con dither de teselas nuevas (control ON/OFF). (o_-)
    providers.systemProperty("organellium.merma.aparicion").orNull?.let {
        systemProperty("organellium.merma.aparicion", it)
    }
    // [DELTA] MERMA (2026-12-24): lupa del catalejo (control ON/OFF). (o_-)
    providers.systemProperty("organellium.merma.zoom").orNull?.let {
        systemProperty("organellium.merma.zoom", it)
    }
    // [DELTA] MERMA (2026-12-24): hilos de tejido de MERMA (1..4, def 2). (o_-)
    providers.systemProperty("organellium.merma.hilos").orNull?.let {
        systemProperty("organellium.merma.hilos", it)
    }
    // [DELTA] FASE A-BIS (2026-12-24): cache de bioma por voxel de cuarto (control ON/OFF). (o_-)
    providers.systemProperty("organellium.merma.biomaCache").orNull?.let {
        systemProperty("organellium.merma.biomaCache", it)
    }
    // [DELTA] FASE A TAMIZ (2026-12-24): mesher greedy de secciones (OFF por defecto). (o_-)
    providers.systemProperty("organellium.mesher.tamiz.greedy").orNull?.let {
        systemProperty("organellium.mesher.tamiz.greedy", it)
    }
    // [DELTA] TAMIZ T2 (2026-12-25): pide VK_EXT_mesh_shader si el device lo soporta (OFF por defecto). (o_-)
    providers.systemProperty("organellium.mesher.tamiz.mesh").orNull?.let {
        systemProperty("organellium.mesher.tamiz.mesh", it)
    }
    // [DELTA] TAMIZ SOMBRAS (2026-12-25): sombras opacas por tabla + cull compute (kill-switch). (o_-)
    providers.systemProperty("organellium.render.table.shadows").orNull?.let {
        systemProperty("organellium.render.table.shadows", it)
    }
    // [DELTA] TAMIZ TRANSLUCIDO (2026-12-25): translucido por tabla + emision ordenada GPU (kill-switch). (o_-)
    providers.systemProperty("organellium.render.table.translucent").orNull?.let {
        systemProperty("organellium.render.table.translucent", it)
    }
    // [DELTA] TAMIZ T3 VERTICE16 (2026-12-25): formato de vertice de 16 B (kill-switch). (o_-)
    providers.systemProperty("organellium.mesher.tamiz.v16").orNull?.let {
        systemProperty("organellium.mesher.tamiz.v16", it)
    }
    // [DELTA] TAMIZ T3 ARENA SPARSE (2026-12-25): paginas dispersas de 1 MB en AreaBuffer. (o_-)
    providers.systemProperty("organellium.mesher.tamiz.arena.sparse").orNull?.let {
        systemProperty("organellium.mesher.tamiz.arena.sparse", it)
    }
    // [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): mesher de cubos por compute (kill-switch). (o_-)
    providers.systemProperty("organellium.mesher.gpu").orNull?.let {
        systemProperty("organellium.mesher.gpu", it)
    }
    // [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): modo VERIFICAR (malla CPU y GPU a la vez, comparar). (o_-)
    providers.systemProperty("organellium.mesher.gpu.verificar").orNull?.let {
        systemProperty("organellium.mesher.gpu.verificar", it)
    }
    // [DELTA] TAMIZ GPU-100 (2026-12-28): tope de quads por parte para forzar/validar el reparto
    // de secciones (default MAX_QUADS = 8192; valor menor solo para pruebas). (^o^)
    providers.systemProperty("organellium.mesher.gpu.corte").orNull?.let {
        systemProperty("organellium.mesher.gpu.corte", it)
    }
    // [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): liquido puro por compute (kill-switch false). (o_-)
    providers.systemProperty("organellium.mesher.gpu.fluidos").orNull?.let {
        systemProperty("organellium.mesher.gpu.fluidos", it)
    }
    // [DELTA] TAMIZ EXTRACCION (2026-12-27): sonda de reparto del coste de ExtraccionMalla (OFF). (o_-)
    providers.systemProperty("organellium.mesher.gpu.sondaExtraccion").orNull?.let {
        systemProperty("organellium.mesher.gpu.sondaExtraccion", it)
    }
    // [DELTA] P7/P8 (2026-10-20/21): el far tier (la luz transportada). Mismo patron orNull: los
    // defaults viven en el codigo (OrganelliumFarField) y forzarlos desde Gradle seria el bug sistemico.
    providers.systemProperty("organellium.light.far").orNull?.let {
        systemProperty("organellium.light.far", it)
    }
    providers.systemProperty("organellium.light.far.gain").orNull?.let {
        systemProperty("organellium.light.far.gain", it)
    }
    providers.systemProperty("organellium.light.far.reach").orNull?.let {
        systemProperty("organellium.light.far.reach", it)
    }
    providers.systemProperty("organellium.light.far.weight").orNull?.let {
        systemProperty("organellium.light.far.weight", it)
    }
    providers.systemProperty("organellium.light.far.bounce").orNull?.let {
        systemProperty("organellium.light.far.bounce", it)
    }
    providers.systemProperty("organellium.light.far.bounceScale").orNull?.let {
        systemProperty("organellium.light.far.bounceScale", it)
    }
    // [DELTA] P8 (2026-10-21): LA SOMBRA DE LAS ENTIDADES (un mob que proyecta su silueta). Default
    // OFF (es un A/B) y NO baja FPS por si sola (todo el calculo es de GPU).
    providers.systemProperty("organellium.light.entityShadow").orNull?.let {
        systemProperty("organellium.light.entityShadow", it)
    }
    providers.systemProperty("organellium.light.entityShadow.strength").orNull?.let {
        systemProperty("organellium.light.entityShadow.strength", it)
    }
    // [DELTA] P8-bis (2026-10-21): EL MODO DEBUG DE LA SOMBRA (pinta la mascara de sombra). Es un
    // INSTRUMENTO (off por defecto) => lo que lo enciende va en un -D (y hay que reenviarlo, o el
    // `JavaExec` no lo hereda y el flag se queda en el daemon: landmine del proyecto).
    providers.systemProperty("organellium.light.shadow.debug").orNull?.let {
        systemProperty("organellium.light.shadow.debug", it)
    }
    // [DELTA] P8-ter (2026-10-21): LA RESOLUCION DE LA SOMBRA (los sub-bloques por bloque: 1, 2 o 4).
    // El default (1) vive en el codigo (`OrganelliumField.SHADOW_LATTICE`) => patron `orNull` (si se
    // forzara aqui, el default del codigo quedaria pisado: el bug sistemico de flags del proyecto).
    // OJO: el atlas se CREA al arrancar con este tamano => el nivel se fija al arrancar (no se puede
    // cambiar en caliente).
    providers.systemProperty("organellium.light.shadow.lattice").orNull?.let {
        systemProperty("organellium.light.shadow.lattice", it)
    }
    // [DELTA] LUMINA (2026-10-21): LAS CUATRO PERILLAS DE LA ILUMINACION (las del menu de opciones
    // y del archivo del jugador). Los defaults viven en el codigo (`LuminaConfig`) => patron `orNull`
    // (si se forzaran aqui, el default del codigo quedaria pisado: el bug sistemico de flags).
    providers.systemProperty("organellium.lumina.enabled").orNull?.let {
        systemProperty("organellium.lumina.enabled", it)
    }
    providers.systemProperty("organellium.lumina.resolution").orNull?.let {
        systemProperty("organellium.lumina.resolution", it)
    }
    providers.systemProperty("organellium.lumina.entityShadows").orNull?.let {
        systemProperty("organellium.lumina.entityShadows", it)
    }
    providers.systemProperty("organellium.lumina.blockShadows").orNull?.let {
        systemProperty("organellium.lumina.blockShadows", it)
    }
    // [DELTA] P8 (2026-10-21): la luz DINAMICA (la antorcha en la mano). El default vive en el
    // codigo (`DynLightSource.ENABLED`, OFF) => con `orNull` no se pisa (bug sistemico de flags).
    providers.systemProperty("organellium.render.dynamicLight.gain").orNull?.let {
        systemProperty("organellium.render.dynamicLight.gain", it)
    }
    providers.systemProperty("organellium.light.far.exclusive").orNull?.let {
        systemProperty("organellium.light.far.exclusive", it)
    }
    // [DELTA] 2026-10-19: "este run ES de harness" => el autopilot falla RAPIDO si no hay request.
    // Sin esto (juego normal) el autopilot queda INERTE y el juego NO se cierra (ver BenchmarkAutoPilot).
    providers.systemProperty("organellium.benchmark.expected").orNull?.let {
        systemProperty("organellium.benchmark.expected", it)
    }
    // [DELTA] 2026-10-19: escala del POM (paralaje) del terreno. Mismo patron orNull: el default (1.0)
    // vive en `PomScale`; pisarlo desde Gradle seria el bug sistemico de flags.
    providers.systemProperty("organellium.render.pom").orNull?.let {
        systemProperty("organellium.render.pom", it)
    }
    // [DELTA] 2026-10-19: zona muerta del ancla de la caja de luz (bloques dentro de la seccion nueva
    // antes de mover la caja). Default 6 en `VoxelOccupancyProbe`.
    providers.systemProperty("organellium.light.box.sticky").orNull?.let {
        systemProperty("organellium.light.box.sticky", it)
    }
    // [DELTA] F-SUN (2026-10-19): sombra del sol/luna (el CSM del vendor) proyectada en el terreno.
    // Mismo patron orNull: el default vive en `SunShadow` (por ahora APAGADO) y forzarlo desde Gradle
    // seria el bug sistemico de flags.
    providers.systemProperty("organellium.render.sunShadow").orNull?.let {
        systemProperty("organellium.render.sunShadow", it)
    }
    // [DELTA] ORACULO (2026-10-17): libro mayor de estados del worldgen. Mismo patron
    // orNull: el default vive en el codigo (ChunkOracle.ENABLED) y forzarlo desde Gradle
    // seria el bug sistemico de flags (ver AGENTS.md).
    providers.systemProperty("organellium.oracle.enabled").orNull?.let {
        systemProperty("organellium.oracle.enabled", it)
    }
            // F8.3b: desv??????????????????????????????????????????o del doFill al engine (-Dorganellium.engine.fill=true, OPT-IN).
            // Sin esta l??????????????????????????????????????????nea el flag no llegaba al JVM del juego -> el fill nunca se activaba.
            systemProperty("organellium.engine.fill", providers.systemProperty("organellium.engine.fill").getOrElse("false"))
            systemProperty("organellium.engine.parallel", providers.systemProperty("organellium.engine.parallel").getOrElse("false"))
            // W2-SURFACE: micro-profiler de buildSurface (sampling del server thread).
            systemProperty("organellium.profile.surface", providers.systemProperty("organellium.profile.surface").getOrElse("false"))
            // LazyCondition profiler ?????????????????????????????????????????????????????????????????????????????????? mide constancia por columna Y.
            systemProperty("organellium.profile.lazycondition", providers.systemProperty("organellium.profile.lazycondition").getOrElse("false"))
            // LazyCondition memoizer ?????????????????????????????????????????????????????????????????????????????????? skip llamadas redundantes (threshold=3).
            systemProperty("organellium.memoize.lazycondition", providers.systemProperty("organellium.memoize.lazycondition").getOrElse("false"))
            // W2.6/W2.7: kill switches de telemetr??????????????????????????????????????????a y bypass (S?????????????????????????????????????????? llega al JVM forked).
            // Sin systemProperty el flag se perd??????????????????????????????????????????a en el fork (lecci??????????????????????????????????????????n B15).
            // W3.11+: fastsetter DEFAULT OFF ?????????????????????????????????????????????????????????????????????????????????? veredicto W2.9: DESCARTADO (+3% SURFACE,
            // ganancia cero) y caus?????????????????????????????????????????? 2 bugs de producci??????????????????????????????????????????n (setUnsaved perdido -> pasto
            // perdido en saves; stale storage tras resize de paleta -> piedra en superficie).
            // Re-activable solo experimental: -Dorganellium.fastsetter=true.
            systemProperty("organellium.fastsetter", providers.systemProperty("organellium.fastsetter").getOrElse("false"))
            systemProperty("organellium.fastsetter.metrics", providers.systemProperty("organellium.fastsetter.metrics").getOrElse("true"))
            systemProperty("organellium.surface.analysis", providers.systemProperty("organellium.surface.analysis").getOrElse("true"))
            // S1 SURFACE (2026-09-19): reemplaza el Suppliers.memoize(lambda) por bloque de
            // SurfaceRules$Context.updateY (~66K allocations/chunk) por un supplier reusado.
            // Kill switch REAL: con OFF el mixin NO se aplica -> baseline vanilla puro.
            systemProperty("organellium.surface.noAllocBiome", providers.systemProperty("organellium.surface.noAllocBiome").getOrElse("false"))

        // [DELTA] (2026-10-28) orNull (NO getOrElse): con getOrElse("false") la propiedad SIEMPRE
        // esta presente en el JVM y el STACK no puede encenderla ("respetada" = false). El
        // default (OFF) vive en el codigo. Mismo motivo en gpu.surface. (x_x)
        providers.systemProperty("organellium.surface.compiledRules").orNull?.let {
            systemProperty("organellium.surface.compiledRules", it)
        }
            // I1 R3: sonda de paridad por bloque (eval vanilla + bytecode en la
            // misma posicion, log de divergencias). Debug, default OFF.
            systemProperty("organellium.surface.parityProbe", providers.systemProperty("organellium.surface.parityProbe").getOrElse("false"))
            // W4.0 (2026-10-08): sonda de luz - timer del BFS real (hilo light) y su
            // batch. Gate de mixins [MixinGate] + salida [LightStats]. Default OFF.
            systemProperty("organellium.light.stats", providers.systemProperty("organellium.light.stats").getOrElse("false"))
            // W4.1 ataque 3 (2026-10-08): partir el batch del light engine (vanilla
            // 1000). batchSize solo tiene efecto con batchSplit=true; clamp 32..1000.
            systemProperty("organellium.light.batchSplit", providers.systemProperty("organellium.light.batchSplit").getOrElse("false"))
            systemProperty("organellium.light.batchSize", providers.systemProperty("organellium.light.batchSize").getOrElse("1000"))
            // W4.1 gate diseno 2a (2026-10-08): probe hit/miss de getLayer (1 corrida
            // diagnostica; los adders por llamada inflan los ms de prop: leer solo la tasa).
            systemProperty("organellium.light.layerProbe", providers.systemProperty("organellium.light.layerProbe").getOrElse("false"))
            // LUX-1.1 (ADR 0013): seeding de cielo columnar (misma semantica/orden que
            // vanilla, primitivas baratas). Gate de paridad obligatorio antes de default ON.
            systemProperty("organellium.lux.skySeeding", providers.systemProperty("organellium.lux.skySeeding").getOrElse("false"))
            // LUX-1.2a (ADR 0013): absorber del flood INTRA-chunk dentro de la lamina de
            // seeding (requiere skySeeding=true). Runtime check dentro del @Overwrite;
            // el aceptacion G0 = floodIncrease DEBE caer en la re-corrida del probe.
            systemProperty("organellium.lux.skySpread", providers.systemProperty("organellium.lux.skySpread").getOrElse("false"))
            // LUX-1.2b-early (B0): re-seed de vecinos al llegar = punto de fijo para los
            // edges faltantes (raiz del wobble: franja de superficie estable-corta).
            systemProperty("organellium.lux.reseedNeighbors", providers.systemProperty("organellium.lux.reseedNeighbors").getOrElse("false"))
            // LUX-1.G0 (ADR 0013): probe de procedencia de enqueues (corrida diagnostica
            // con light.stats=true; decide el corte de LUX-1.2).
            systemProperty("organellium.lux.skyProbe", providers.systemProperty("organellium.lux.skyProbe").getOrElse("false"))
            // W3.10: kill switch FastNoise-style bypass (default ON, vive en el CODIGO).
            // [DELTA] 2026-10-20: reforward con `orNull` (NO getOrElse): el default vive en el
            // codigo (`OrganelliumNoiseFillDispatcher`), asi el dev y el JAR INSTALADO se
            // comportan igual. Con getOrElse("true") el jar (sin Gradle) quedaba OFF.
            providers.systemProperty("organellium.fastnoise").orNull?.let {
                systemProperty("organellium.fastnoise", it)
            }
            // SmoothChunkSending (antes SIN reforward -> con EngineAutoConfig el archivo
            // lo pondria ON en dev y cambiaria el baseline de todos los benches).
            //
            // [DELTA] 2026-10-20 - reforward con `orNull` (NO getOrElse("false")): el default
            // (ON) vive en el CODIGO (`SmoothChunkSendingMixin`) y en el auto-config. Antes el
            // Gradle lo forzaba a OFF en DEV mientras el JAR INSTALADO lo dejaba ON =>
            // **dev != jar** (el bench media un build que el jugador no tiene). Ahora el -D
            // explicito manda y si no viene manda el codigo => DEV == JAR.
            // NOTA: el baseline de los benches cambia (smoothSending ahora ON en dev):
            // los numeros viejos del ledger son de un build que ya no existe.
            providers.systemProperty("organellium.smoothSending").orNull?.let {
                systemProperty("organellium.smoothSending", it)
            }
            // W-GPU G3c-wire: llenado de esquinas del interpolador via GPU (default OFF).
            systemProperty("organellium.gpu.fill", providers.systemProperty("organellium.gpu.fill").getOrElse("false"))
            // GPU-R (2026-10-18): `getOrElse("true")` PISABA el default del CODIGO
            // (OrganelliumDfClCompiler.FP32 lee "false") => el juego corria un modo
            // experimental que NINGUN test ejecutaba, con el readback roto (host 8 B/entrada
            // vs kernel float 4 B/entrada) => terreno CORRUPTO in-game (96% mismatches,
            // denormales constantes 1.587e-314). Reproducir: GpuReadbackParityTest con
            // -Dorganellium.gpu.fp32=true. Patron correcto (regla de flags de AGENTS.md):
            // orNull -> sin -D explicito, manda el default del codigo.
            providers.systemProperty("organellium.gpu.fp32").orNull
                ?.let { systemProperty("organellium.gpu.fp32", it) }
            systemProperty("organellium.gpu.batch4x4", providers.systemProperty("organellium.gpu.batch4x4").getOrElse("false"))
            systemProperty("organellium.gpu", providers.systemProperty("organellium.gpu").getOrElse("auto"))
        // [DELTA] (2026-10-28) orNull por el mismo motivo que surface.compiledRules. (x_x)
        providers.systemProperty("organellium.gpu.surface").orNull?.let {
            systemProperty("organellium.gpu.surface", it)
        }
            // W-S5: kill switch GPU OreFeature MVP (default OFF; -Dorganellium.gpu.orefeature=true).
            systemProperty("organellium.gpu.orefeature", providers.systemProperty("organellium.gpu.orefeature").getOrElse("false"))
            // W-Batching: batching general para fases worldgen (default OFF; -Dorganellium.batch.enabled=true).
            systemProperty("organellium.batch.enabled", providers.systemProperty("organellium.batch.enabled").getOrElse("false"))
            systemProperty("organellium.batch.size", providers.systemProperty("organellium.batch.size").getOrElse("4"))
            systemProperty("organellium.batch.timeoutMs", providers.systemProperty("organellium.batch.timeoutMs").getOrElse("5"))
systemProperty("organellium.profile.timeline", providers.systemProperty("organellium.profile.timeline").getOrElse("false"))
            // W-S4: kill switch FEATURES profiler (default OFF; -Dorganellium.profile.features=true).
            systemProperty("organellium.profile.features", providers.systemProperty("organellium.profile.features").getOrElse("false"))
// Ribosoma (ADR 0010): kill switches del modulo FEATURES - REGLA: todo flag
// organellium.* nuevo DEBE estar aqui, sino Gradle no lo pasa al juego y el
// A/B mide humo (bug de los 23 flags fantasma).
systemProperty("organellium.ribosome.planner", providers.systemProperty("organellium.ribosome.planner").getOrElse("false"))
systemProperty("organellium.ribosome.placeloop", providers.systemProperty("organellium.ribosome.placeloop").getOrElse("false"))
systemProperty("organellium.ribosome.regionio", providers.systemProperty("organellium.ribosome.regionio").getOrElse("false"))
systemProperty("organellium.ribosome.ore", providers.systemProperty("organellium.ribosome.ore").getOrElse("false"))
systemProperty("organellium.ribosome.stats", providers.systemProperty("organellium.ribosome.stats").getOrElse("false"))
systemProperty("organellium.ribosome.orerust", providers.systemProperty("organellium.ribosome.orerust").getOrElse("false"))
systemProperty("organellium.profile.timeline.out",
    providers.systemProperty("organellium.profile.timeline.out")
        .getOrElse(rootProject.layout.buildDirectory.file("cpu-gpu-timeline.csv").get().asFile.absolutePath))
systemProperty("organellium.vertigo", providers.systemProperty("organellium.vertigo").getOrElse("true"))
systemProperty("organellium.vertigo.yWeight", providers.systemProperty("organellium.vertigo.yWeight").getOrElse("4.0"))
systemProperty("organellium.vertigo.minQueue", providers.systemProperty("organellium.vertigo.minQueue").getOrElse("8"))
            // P1 SUPERFICIE: comparador de paridad de chunks (dump post-SURFACE).
            val parityLabel = providers.systemProperty("organellium.parity.label").getOrElse("run")
            systemProperty("organellium.parity.dump", providers.systemProperty("organellium.parity.dump").getOrElse("false"))
            systemProperty("organellium.parity.label", parityLabel)
            systemProperty("organellium.parity.out",
                providers.systemProperty("organellium.parity.out")
                    .getOrElse(rootProject.layout.buildDirectory.file("parity-$parityLabel.txt").get().asFile.absolutePath))
            // LUX-0 (2026-10-08): paridad de LUZ - label vacio = OFF (dump en la salida
            // del autopilot, tras DRAIN). out por defecto en build/ (mismo patron arriba).
            val lightParityLabel = providers.systemProperty("organellium.light.parity").getOrElse("")
            systemProperty("organellium.light.parity", lightParityLabel)
            systemProperty("organellium.light.parity.out",
                providers.systemProperty("organellium.light.parity.out")
                    .getOrElse(rootProject.layout.buildDirectory.file("light-parity-$lightParityLabel.txt").get().asFile.absolutePath))
            // B0 de LUX-1.2b (2026-10-08): chunks con vertido de celdas crudas (sky) para
            // ver la divergencia de atractores a nivel celda. Default vacio = OFF.
            systemProperty("organellium.light.parity.detail", providers.systemProperty("organellium.light.parity.detail").getOrElse(""))
            // D1 del plan D (ADR 0013): probe de reparacion canonica (requiere
            // parity activo + detail con los chunks; corre al final del dump).
            systemProperty("organellium.lux.repairProbe", providers.systemProperty("organellium.lux.repairProbe").getOrElse("false"))
            // Q-1 (ADR 0013 / light-quality s.1): termino direccional del sol en los
            // shaders de chunks (USE_SUN_DIRECTIONAL; sesion constante, RESTART).
            systemProperty("organellium.render.sunDirectional", providers.systemProperty("organellium.render.sunDirectional").getOrElse("false"))
                          // [DELTA] 2026-10-19: el backend CANONICO es VULKAN (declarado por el General). El
              // default de esta tarea era `gl` => una corrida de desarrollo normal (sin -D) NO mostraba
              // NADA de la luz nueva: el campo de irradiancia, la grilla de ocupacion y los shaders del
              // terreno viven en el arbol de Vulkan, y con `gl` el MixinPlugin apaga sus mixins. El
              // sintoma habria sido "el sistema de luz no hace nada", que es el peor sintoma posible.
              // Se puede volver atras con -Dorganellium.render.backend=gl (el camino GL queda como
              // legacy, no se borra).
              systemProperty("organellium.render.backend", providers.systemProperty("organellium.render.backend").getOrElse("vulkan"))
            systemProperty("organellium.render.gaussianAA", providers.systemProperty("organellium.render.gaussianAA").getOrElse("false"))
            // [DELTA] D-3 -> BASE (2026-10-12): dynamic rendering (VK_KHR_dynamic_rendering) es
            // la BASE del renderer; DEFAULT ON. La property es ahora KILL-SWITCH:
            // -Dorganellium.render.dynamicRendering=false vuelve al render pass clasico.
            systemProperty("organellium.render.dynamicRendering", providers.systemProperty("organellium.render.dynamicRendering").getOrElse("true"))
            // [DELTA] U1 R4: samples MSAA del Gaussian AA (solo 2|4 validos; otro => 4).
            systemProperty("organellium.render.aaSamples", providers.systemProperty("organellium.render.aaSamples").getOrElse("4"))
            // [DELTA] debug (2026-10-13): repro automatico de la banda del atardecer
            // (fuerza horas de sunset + captura sola en run/screenshots). Default OFF.
            systemProperty("organellium.debug.sunsetShot", providers.systemProperty("organellium.debug.sunsetShot").getOrElse("false"))
            // [DELTA] DepthEdgeAA v5: post fullscreen guiado por depth resuelta
            // (default OFF => camino vanilla byte-identico). SELECTIVO: el clasificador
            // mide el paso de depth linealizada en UNIDADES DE BLOQUE; low/high =
            // rampa smoothstep (nitido < low, blend >= high). Los viejos knobs t0/t1
            // (ratio adimensional) fueron REEMPLAZADOS. debug = off|mask|delta.
            // [DELTA 2026-10-14] FIX: se reenviaba con getOrElse("false") => la property
            // estaba SIEMPRE materializada en el JVM del juego (en "false" cuando el
            // usuario no la paso). Eso rompio el default-ON de gateEnabled() (que
            // esperaba null para "ausente") => el GATE QUEDO APAGADO en toda corrida dev
            // y el build 9112014f promediaba en TODOS los pixeles (el artefacto
            // original). Ahora solo se reenvia si el usuario la paso (patron orNull, como
            // aaLevel); ausente => null => gate ON por defecto. flagOn() sigue leyendo
            // "false" por su default, asi que active()/Off no cambian.
            providers.systemProperty("organellium.render.depthEdgeAA").orNull?.let {
                systemProperty("organellium.render.depthEdgeAA", it)
            }
            // [DELTA] AA: override de nivel para pruebas (0..3). Si la sesion NO lo setea
            // no se envia => manda el nivel del menu/config (AaOptions.mode()).
            providers.systemProperty("organellium.render.aaLevel").orNull?.let {
                systemProperty("organellium.render.aaLevel", it)
            }

            // [DELTA 2026-10-14] AA nuevos (FXAA + MSAA de diagnostico). SIN ESTO el flag NO
            // llega al juego (JavaExec no hereda system properties) y el A/B mide humo: paso
            // exactamente eso en la primera corrida de FXAA (corrio el GAA, no el FXAA).
            providers.systemProperty("organellium.render.fxaa").orNull?.let {
                systemProperty("organellium.render.fxaa", it)
            }

            providers.systemProperty("organellium.render.msaa").orNull?.let {
                systemProperty("organellium.render.msaa", it)
            }

            providers.systemProperty("organellium.render.hqaa").orNull?.let {
                systemProperty("organellium.render.hqaa", it)
            }

            providers.systemProperty("organellium.render.hqaa.debug").orNull?.let {
                systemProperty("organellium.render.hqaa.debug", it)
            }
            // [DELTA v10] Reparto espacial/temporal del resolve por SELECCION
            // (docs/architecture/aa-gaussian.md). Solo se reenvia si la sesion lo setea.
            providers.systemProperty("organellium.render.aaSpatial").orNull?.let {
                systemProperty("organellium.render.aaSpatial", it)
            }
            providers.systemProperty("organellium.render.aaTemporal").orNull?.let {
                systemProperty("organellium.render.aaTemporal", it)
            }

            providers.systemProperty("organellium.render.aaJitter").orNull?.let {
                systemProperty("organellium.render.aaJitter", it)
            }

            providers.systemProperty("organellium.render.aaDither").orNull?.let {
                systemProperty("organellium.render.aaDither", it)
            }
            // [DELTA v10] Render scale por launch (supersampling para el smoke/A-B del AA).
            providers.systemProperty("organellium.render.renderScale").orNull?.let {
                systemProperty("organellium.render.renderScale", it)
            }
            // [DELTA v10] Traza del estado de cada clear (caza el crash del gametest Vulkan).
            providers.systemProperty("organellium.debug.clearTrace").orNull?.let {
                systemProperty("organellium.debug.clearTrace", it)
            }
            providers.systemProperty("organellium.debug.transitionTrace").orNull?.let {
                systemProperty("organellium.debug.transitionTrace", it)
            }
            // [DELTA] Diagnostico del TAA (peso del acumulador pintado en pantalla).
            providers.systemProperty("organellium.render.vsrDebug").orNull?.let {
                systemProperty("organellium.render.vsrDebug", it)
            }
            // [DELTA] AA: estos dos NO fuerzan default -> el default vive en el CODIGO
            // (DepthEdgeAA.DEFAULT_EDGE_BLOCKS_*). Forzar "1.5"/"3.0" aca SIEMPRE seteaba
            // la property y pisaba el default del codigo (bug sistemico de flags: el A/B
            // med??????????????????????????????????????????a humo). Ahora solo se reenvia si la sesion la setea explicitamente.
            providers.systemProperty("organellium.render.depthEdgeAA.edgeBlocksLow").orNull?.let {
                systemProperty("organellium.render.depthEdgeAA.edgeBlocksLow", it)
            }
            providers.systemProperty("organellium.render.depthEdgeAA.edgeBlocksHigh").orNull?.let {
                systemProperty("organellium.render.depthEdgeAA.edgeBlocksHigh", it)
            }

            providers.systemProperty("organellium.render.depthEdgeAA.curvNoise").orNull?.let {
                systemProperty("organellium.render.depthEdgeAA.curvNoise", it)
            }

            providers.systemProperty("organellium.render.depthEdgeAA.curvRel").orNull?.let {
                systemProperty("organellium.render.depthEdgeAA.curvRel", it)
            }
            providers.systemProperty("organellium.render.depthEdgeAA.msaaCurvRel").orNull?.let {
                systemProperty("organellium.render.depthEdgeAA.msaaCurvRel", it)
            }

            providers.systemProperty("organellium.render.depthEdgeAA.response").orNull?.let {
                systemProperty("organellium.render.depthEdgeAA.response", it)
            }

            // [DELTA PlaneEdgeAA 2026-10-14] mascara por IDENTIDAD DE PLANO
            // (docs/architecture/aa-plane-edge.md). Mismo patron orNull: el default vive en
            // el CODIGO (PlaneEdgeAA.enabled() = true), asi que forzarlo aca lo pisaria.
            providers.systemProperty("organellium.render.planeEdgeAA").orNull?.let {
                systemProperty("organellium.render.planeEdgeAA", it)
            }
            providers.systemProperty("organellium.render.planeEdgeAA.stepThreshold").orNull?.let {
                systemProperty("organellium.render.planeEdgeAA.stepThreshold", it)
            }
            providers.systemProperty("organellium.render.planeEdgeAA.perpendicularAA").orNull?.let {
                systemProperty("organellium.render.planeEdgeAA.perpendicularAA", it)
            }
            providers.systemProperty("organellium.render.planeEdgeAA.debug").orNull?.let {
                systemProperty("organellium.render.planeEdgeAA.debug", it)
            }
            // [DELTA] L3-Vulkan: glow/bloom (post-proceso Dual-Kawase, default OFF). Mismo
            // patron orNull: el default vive en el CODIGO (KawaseOptions) y forzarlo aca lo
            // pisaria (bug sistemico de flags). Sin el reforward el -D se queda en el build y
            // el juego corre con el DEFAULT => todo lo medido es humo.
            providers.systemProperty("organellium.render.glow").orNull?.let {
                systemProperty("organellium.render.glow", it)
            }
            providers.systemProperty("organellium.render.bloom").orNull?.let {
                systemProperty("organellium.render.bloom", it)
            }
            providers.systemProperty("organellium.render.glow.gain").orNull?.let {
                systemProperty("organellium.render.glow.gain", it)
            }
            providers.systemProperty("organellium.render.bloom.gain").orNull?.let {
                systemProperty("organellium.render.bloom.gain", it)
            }
            providers.systemProperty("organellium.render.glow.threshold").orNull?.let {
                systemProperty("organellium.render.glow.threshold", it)
            }
            providers.systemProperty("organellium.render.bloom.threshold").orNull?.let {
                systemProperty("organellium.render.bloom.threshold", it)
            }
            systemProperty("organellium.render.depthEdgeAA.debug", providers.systemProperty("organellium.render.depthEdgeAA.debug").getOrElse("off"))
            // P1 SUPERFICIE: fast-paths de SurfaceSystem (I2-I4). I1 REVERTIDO
            // (fiddle de biomas = paridad imposible por celda; ganancia cero).
            // W2 threading: fases desviadas del hilo worldgen a pool propio (default OFF desde 2026-08-27).
            // A/B final mostr?????????????????????????????????????????? +36.7% tiempo por chunk individual con threading ON ?????????????????????????????????????????????????????????????????????????????????? la contenci??????????????????????????????????????????n del pool
            // supera la ganancia de paralelismo para singleplayer. Para multiplayer, usar:
            // -Dorganellium.threading.phases=surface,carvers
            systemProperty("organellium.threading.phases", providers.systemProperty("organellium.threading.phases").getOrElse("off"))
            // M1 (docs/perf/plan-own-flow.md): driver de generacion propio. Vanilla dirige TODA
            // la generacion desde un hilo (worldgenMailbox); con esto las tasks van a nuestro
            // pool. Default OFF.
            systemProperty("organellium.driver.parallel", providers.systemProperty("organellium.driver.parallel").getOrElse("false"))
        // M1': exclusion mutua REAL en la escritura del PalettedContainer, en vez del detector de
        // vanilla (que aborta y filtra el permiso -> contenedor envenenado). Kill switch REAL:
        // con OFF el mixin NO se aplica y queda el detector original.
        systemProperty("organellium.section.lock", providers.systemProperty("organellium.section.lock").getOrElse("false"))
        // Modo MEDICION de techo: el mixin aplica pero acquire/release son no-ops (ni lock ni
        // detector). Sirve para medir cuanto ganaria el driver si las escrituras fueran gratis.
        systemProperty("organellium.section.lock.noop", providers.systemProperty("organellium.section.lock.noop").getOrElse("false"))
        // Override de la separacion de admision, solo para EXPERIMENTOS de techo. -1 = usar la
        // huella medida de la piramide (valor correcto de produccion).
        systemProperty("organellium.driver.separation", providers.systemProperty("organellium.driver.separation").getOrElse("-1"))
        // Hilos PROPIOS del driver (0 = compartir el pool de fases, que es el default y esta
        // medido como error: el driver le roba los hilos al trabajo pesado).
        systemProperty("organellium.driver.threads", providers.systemProperty("organellium.driver.threads").getOrElse("0"))
        // E1 (2026-10-06): ventana de admision del pregen (chunks en vuelo).
        // [DELTA] (2026-10-29) reforward con `orNull` (NO getOrElse): el default (el del PERFIL,
        // `PregenPace`) vive en el CODIGO. Con `getOrElse("128")` el kts PISABA el perfil pasivo y
        // la ventana volvia a 128 en dev => justo el pregen agresivo que esta campana viene a
        // quitar, y encima dev y JAR instalado habrian diferido. Mismo patron que
        // `purge`/`syncRelease` (ver `scripts/audit_flag_defaults.py`). (x_x)
        providers.systemProperty("organellium.pregen.window").orNull?.let {
            systemProperty("organellium.pregen.window", it)
        }
        // [DELTA] (2026-10-29) GOBERNADOR DEL PREGEN (perfil + banderas sueltas). El default
        // (pasivo: pace 8/s, duty 1/4, ventana 32, cede al live) vive en `PregenPace`; aqui solo
        // se reenvia lo que el usuario escriba. (o_-)
        providers.systemProperty("organellium.pregen.perfil").orNull?.let {
            systemProperty("organellium.pregen.perfil", it)
        }
        providers.systemProperty("organellium.pregen.pace").orNull?.let {
            systemProperty("organellium.pregen.pace", it)
        }
        providers.systemProperty("organellium.pregen.duty").orNull?.let {
            systemProperty("organellium.pregen.duty", it)
        }
        providers.systemProperty("organellium.pregen.yield").orNull?.let {
            systemProperty("organellium.pregen.yield", it)
        }
        providers.systemProperty("organellium.pregen.yield.mspt").orNull?.let {
            systemProperty("organellium.pregen.yield.mspt", it)
        }
        // [DELTA] (2026-10-18): demanda MULTI-OLA (regiones separadas admitidas intercaladas).
        providers.systemProperty("organellium.pregen.split").orNull?.let {
            systemProperty("organellium.pregen.split", it)
        }
        providers.systemProperty("organellium.pregen.split.stride").orNull?.let {
            systemProperty("organellium.pregen.split.stride", it)
        }
        // E2b: ventana ADAPTATIVA - sonda de escalera (base*2/base*4/base/2) con veto
        // de heap, deja la mejor medida. Default OFF.
        systemProperty("organellium.pregen.window.auto", providers.systemProperty("organellium.pregen.window.auto").getOrElse("false"))
        // E3 spike: prewarm de SS por delante del frente (atiaca D=99%).
        // Valores: off | ahead (o "true") | all. Screening: D -46%, 0 errores.
        systemProperty("organellium.pregen.sswarm", providers.systemProperty("organellium.pregen.sswarm").getOrElse("off"))
        // E2b: duracion de la sonda y warmup en segundos (ventana adaptativa).
        systemProperty("organellium.pregen.window.probeSec", providers.systemProperty("organellium.pregen.window.probeSec").getOrElse("10"))
        systemProperty("organellium.pregen.window.warmupSec", providers.systemProperty("organellium.pregen.window.warmupSec").getOrElse("10"))
        // L1 (muro de luz): purga activa del carril liberado (re-dispara la recomputa
        // de niveles que vanilla congela) para que los chunks atras del frente se
        // [DELTA] 2026-10-20: reforward con `orNull` (NO getOrElse): el default (ON) vive en el
        // codigo (`OrganelliumPregenDriver`), para que dev y JAR INSTALADO coincidan.
        providers.systemProperty("organellium.pregen.purge").orNull?.let {
            systemProperty("organellium.pregen.purge", it)
        }
        // L1: liberacion SINCOLA de tareas canceladas (fuera del sorter, cuyo bucket
        // de queueLevel 42+ se starvea todo el pregen) - desatoca generationRefCount
        // y permite descargas mid-run.
        // [DELTA] 2026-10-20: reforward con `orNull` (NO getOrElse): el default (ON) vive en el
        // codigo (`ChunkMapDispatchMixin` + `ChunkGenerationTaskMixin`), para que dev y JAR
        // INSTALADO coincidan. Con getOrElse("true") el muro anti-claims-huerfanos quedaba OFF
        // en el jar => los chunks viejos no se descargaban => area nueva que no llegaba.
        providers.systemProperty("organellium.pregen.syncRelease").orNull?.let {
            systemProperty("organellium.pregen.syncRelease", it)
        }
        // [DELTA] (2026-10-27) S3-a LA BOMBA: rondas extra de orquestacion dentro del mismo
        // tick del pregen (decidir si el metronomo del W~2.1s era el compas del tick). Default
        // 0 en el codigo; ?????? forzar aqui. orNull porque vive en el codigo. (mu_mu)
        providers.systemProperty("organellium.pregen.pump.rounds").orNull?.let {
            systemProperty("organellium.pregen.pump.rounds", it)
        }
        // [DELTA] (2026-10-27) S3-c cell-warm: pedir las celdas del frente EN la admision.
        providers.systemProperty("organellium.coral.celda.warm").orNull?.let {
            systemProperty("organellium.coral.celda.warm", it)
        }
        providers.systemProperty("organellium.coral.celda.warm.max").orNull?.let {
            systemProperty("organellium.coral.celda.warm.max", it)
        }
        // [DELTA] (2026-10-27) S3-d robo de cohorte (wake batch por bloque 4x4).
        providers.systemProperty("organellium.dispatch.cohorte").orNull?.let {
            systemProperty("organellium.dispatch.cohorte", it)
        }
        providers.systemProperty("organellium.dispatch.cohorte.lado").orNull?.let {
            systemProperty("organellium.dispatch.cohorte.lado", it)
        }
        // [DELTA] (2026-10-27) S3-e sonda de wait-set (corrida diagnostica).
        providers.systemProperty("organellium.probe.waitset").orNull?.let {
            systemProperty("organellium.probe.waitset", it)
        }
        // [DELTA] (2026-10-27) S3-g override de simulation distance (test near/far) y margen.
        providers.systemProperty("organellium.pregen.simdist").orNull?.let {
            systemProperty("organellium.pregen.simdist", it)
        }
        providers.systemProperty("organellium.pregen.margin").orNull?.let {
            systemProperty("organellium.pregen.margin", it)
        }
        // [DELTA] (2026-10-27) Cronometro de fases del beat (diagnostico del batch).
        providers.systemProperty("organellium.coral.latido.fases").orNull?.let {
            systemProperty("organellium.coral.latido.fases", it)
        }
        // [DELTA] (2026-10-27) ADR-0019 PASEO (generacion push): set completo al game JVM.
        listOf(
            "organellium.paseo",
            "organellium.paseo.promo",
            "organellium.paseo.pasos",
            "organellium.paseo.ms",
            "organellium.paseo.beatMs",
            "organellium.paseo.max",
            "organellium.paseo.objetivo",
            "organellium.paseo.radio",
            "organellium.paseo.ring",
            "organellium.paseador.prioridad",
        ).forEach { clave ->
            providers.systemProperty(clave).orNull?.let { systemProperty(clave, it) }
        }
        // [DELTA] (2026-10-27) ADR-0020 PASTOR (scheduler propio): las 6 banderas del contrato 2.5
        // al game JVM. Patron orNull: el default vive en el CODIGO (arranque apagado, 4 hilos,
        // ring 12, surface, radio 16, reimpulso 8) y forzarlo desde Gradle seria el bug sistemico
        // de flags que ya convirtio dos A/B en "dos veces la misma configuracion" (L9). (mu_mu)
        listOf(
            "organellium.pastor",
            "organellium.pastor.hilos",
            "organellium.pastor.ring",
            "organellium.pastor.objetivo",
            "organellium.pastor.radio",
            "organellium.pastor.reimpulso",
            "organellium.pastor.espectador",
            "organellium.pastor.producto",
            "organellium.pastor.producto.estricto",
            "organellium.pastor.oleada",
            "organellium.pastor.bomba",
            "organellium.pastor.bomba.hilos",
            "organellium.pastor.bomba.capa",
            "organellium.pastor.bomba.capa.hilos",
            "organellium.gpu.carvers",
            "organellium.gpu.carvers.ventana.us",
            "organellium.gpu.carvers.tramos",
            "organellium.gpu.carvers.resolutor",
            "organellium.gpu.carvers.resolutor.probe",
            "organellium.polisoma",
            "organellium.polisoma.sonda",
            "organellium.polisoma.heightmap.par",
            "organellium.polisoma.heightmap.hilos",
            "organellium.gpu.luz.seeding",
            "organellium.gpu.luz.seeding.probe",
            // [DELTA] (2026-10-28) G2-bis VOLCADO POR SECCIONES del NOISE: interruptor + sonda.
            // Mismo patron orNull (el default OFF vive en el codigo). (o_o)
            "organellium.noise.volcado",
            "organellium.noise.volcado.probe",
        ).forEach { clave ->
            providers.systemProperty(clave).orNull?.let { systemProperty(clave, it) }
        }
        // Scheduler completo (P2+P3): dirige a nivel de STEP con el DAG + orden de color.
        // Kill switch REAL: con OFF el @Overwrite corre el camino de vanilla exacto.
        systemProperty("organellium.scheduler", providers.systemProperty("organellium.scheduler").getOrElse("false"))
        // F2 (ADR 0012): orden por CRITICIDAD en la cola del LayerScheduler
        // (capa ASC primero = servir la banda-ahead de SS que todos esperan).
        systemProperty("organellium.scheduler.critical", providers.systemProperty("organellium.scheduler.critical").getOrElse("false"))
        // [DELTA] 2026-10-21 - LA VALVULA (F1 del Corazon): el SS en sombra => el SR ya no
        // espera al status SS de los 17x17 vecinos => la OLA (radio 8) se rompe.
        // Default OFF (vive en el codigo) => patron orNull.
        providers.systemProperty("organellium.corazon.valvula").orNull?.let {
            systemProperty("organellium.corazon.valvula", it)
        }
        // [DELTA] 2026-10-21 - EL CORAZON (ADR 0016): la continuacion de la tarea vuelve al
        // SET LOCAL del drain => 0 vueltas a la cola (medido: 8,1 por chunk antes).
        // Default OFF (vive en el codigo) => patron orNull (forzar aqui pisaria el default).
        providers.systemProperty("organellium.scheduler.corazon").orNull?.let {
            systemProperty("organellium.scheduler.corazon", it)
        }
            // FEATURES paralelo (2026-09-21): area lock 3x3 por blockStateWriteRadius(1).
            // Requiere motor ON. Default OFF: el lock evita corrupcion, pero el ORDEN entre
            // escrituras solapadas de chunks vecinos queda a merced del scheduler.
            systemProperty("organellium.threading.features", providers.systemProperty("organellium.threading.features").getOrElse("false"))
        // [DELTA] (2026-10-18) MEDICION: FEATURES con area lock pero SIN FeaturesOrderGate.
        // Separa "FEATURES se puede paralelizar" de "el gate lo mata". Patron orNull: el
        // default (false) vive en el codigo.
        providers.systemProperty("organellium.threading.features.lock").orNull?.let {
            systemProperty("organellium.threading.features.lock", it)
        }
        // [DELTA] (2026-10-18): tamano del pool de offload. Default en el codigo (min(6, cores-2)).
        providers.systemProperty("organellium.threading.pool").orNull?.let {
            systemProperty("organellium.threading.pool", it)
        }
        // [DELTA] (2026-10-18): SS+SR (fases sincronicas de vanilla) al pool.
        providers.systemProperty("organellium.threading.mailbox").orNull?.let {
            systemProperty("organellium.threading.mailbox", it)
        }
        // [DELTA] (2026-10-18): caminata server-side del harness live + su lookahead.
        providers.systemProperty("organellium.live.serverwalk").orNull?.let {
            systemProperty("organellium.live.serverwalk", it)
        }
        providers.systemProperty("organellium.live.lookahead").orNull?.let {
            systemProperty("organellium.live.lookahead", it)
        }
        // [DELTA] (2026-10-18) F1b.2: diseccion de fases durante el run LIVE (default FALSE:
        // la sonda contiende, y encenderla cambia el numero publicado).
        providers.systemProperty("organellium.live.phasedissect").orNull?.let {
            systemProperty("organellium.live.phasedissect", it)
        }
        // [DELTA] (2026-10-18) F1b.3: corredor de pre-generacion por delante del jugador (default OFF).
        listOf(
            "organellium.live.corridor",
            "organellium.live.corridor.ahead",
            "organellium.live.corridor.width",
            "organellium.live.corridor.half",
        ).forEach { name ->
            providers.systemProperty(name).orNull?.let { value -> systemProperty(name, value) }
        }
        // [DELTA] (2026-10-18): relajacion de la barrera de capa de ChunkGenerationTask.
        providers.systemProperty("organellium.barrier.relax").orNull?.let {
            systemProperty("organellium.barrier.relax", it)
        }
        // [DELTA] (2026-10-18): vectorizacion del fill de densidad.
        providers.systemProperty("organellium.fill.vector").orNull?.let {
            systemProperty("organellium.fill.vector", it)
        }
        // [DELTA] (2026-10-18) F1c: evaluador PLANO (CPU) del arbol de densidad. El default (FALSE)
        // vive en el CODIGO (DensityFunctionAp2ProgramMixin): patron orNull para no pisarlo.
        providers.systemProperty("organellium.df.cpuprogram").orNull?.let {
            systemProperty("organellium.df.cpuprogram", it)
        }
        // [DELTA] (2026-10-18) F1b.9: sonda del acuifero (default FALSE en el codigo del mixin).
        providers.systemProperty("organellium.aquifer.probe").orNull?.let {
            systemProperty("organellium.aquifer.probe", it)
        }
        // [DELTA] (2026-10-18) F1b.13: contador de evaluaciones de interpolador (default FALSE).
        providers.systemProperty("organellium.fill.probe.interp").orNull?.let {
            systemProperty("organellium.fill.probe.interp", it)
        }
        // [DELTA] (2026-10-18) F1b.13: hoisting del lerp3 en el interpolador (default FALSE).
        providers.systemProperty("organellium.fill.lerp3hoist").orNull?.let {
            systemProperty("organellium.fill.lerp3hoist", it)
        }
        // [DELTA] (2026-10-18) F1b.24: salteo de celdas uniformes (CellBounds). El flag de la FEATURE
        // esta reservado; la sonda es la que se usa primero (mide sin cambiar comportamiento).
        providers.systemProperty("organellium.fill.cellbounds.probe").orNull?.let {
            systemProperty("organellium.fill.cellbounds.probe", it)
        }
        providers.systemProperty("organellium.fill.cellbounds").orNull?.let {
            systemProperty("organellium.fill.cellbounds", it)
        }
        // [DELTA] (2026-10-18) F1b.28: loops indexados en updateForY/X/Z (bit-exacto).
        providers.systemProperty("organellium.fill.indexedloops").orNull?.let {
            systemProperty("organellium.fill.indexedloops", it)
        }
        // Kill-switch del modo SOLID del salteo (la rama que ESCRIBE bloques => se valida aparte).
        providers.systemProperty("organellium.fill.cellbounds.solid").orNull?.let {
            systemProperty("organellium.fill.cellbounds.solid", it)
        }
        // F1b.29: sharing de slices entre chunks vecinos.
        providers.systemProperty("organellium.fill.sharednoise").orNull?.let {
            systemProperty("organellium.fill.sharednoise", it)
        }
        // [DELTA] (2026-10-18) F1b.15: salida temprana "high air" del acuifero (default FALSE).
        providers.systemProperty("organellium.aquifer.highair").orNull?.let {
            systemProperty("organellium.aquifer.highair", it)
        }
        // [DELTA] (2026-10-18) F1b.16: drenaje mid-tick (default FALSE) + su intervalo.
        providers.systemProperty("organellium.midtick.drain").orNull?.let {
            systemProperty("organellium.midtick.drain", it)
        }
        providers.systemProperty("organellium.midtick.interval").orNull?.let {
            systemProperty("organellium.midtick.interval", it)
        }
        // [DELTA] (2026-10-18) F1b.19: area lock no bloqueante para FEATURES (default FALSE).
        providers.systemProperty("organellium.features.asyncLock").orNull?.let {
            systemProperty("organellium.features.asyncLock", it)
        }
        // [DELTA] (2026-10-18) F1b.20: cap de tareas en vuelo del LayerScheduler (0 = sin cap).
        providers.systemProperty("organellium.scheduler.maxInFlight").orNull?.let {
            systemProperty("organellium.scheduler.maxInFlight", it)
        }
            systemProperty("organellium.engine.parallelPhases", providers.systemProperty("organellium.engine.parallelPhases").getOrElse("biomes,structure_references"))
            systemProperty("organellium.engine.force", providers.systemProperty("organellium.engine.force").getOrElse("false"))
            // F8.4.C: parallel NOISE phase ?????????????????????????????????????????????????????????????????????????????????? submit EngineChunkFiller.fill() to worker pool.
            systemProperty("organellium.engine.noiseParallel", providers.systemProperty("organellium.engine.noiseParallel").getOrElse("false"))
            systemProperty("organellium.engine.parity.dimensions", providers.systemProperty("organellium.engine.parity.dimensions").getOrElse(""))
            // FASE 2.9: motor de worldgen (scheduler-driven) + prioridad por jugador.
            // CRITICO: sin estos systemProperty los -D se quedan en el daemon de Gradle y
            // el cliente REAL corre con motor OFF -> la inversion de control nunca se
            // ejecuta ni se mide en graficos (solo en gametest, que la activa por runtime).
            //
            // [DELTA] 2026-10-20 - REFORWARD CON `orNull` (NO getOrElse("false")):
            // el default del MOTOR lo decide `EngineAutoConfig` (config/organellium-engine.properties:
            // motor ON si cores>=4). Con getOrElse("false") el build de DEV corria con el motor
            // APAGADO mientras el JAR INSTALADO (sin Gradle) lo corria ENCENDIDO => **el juego
            // que se juega NO es el que se mide** (y al rev??????????????????????????????????????????s: el area con FEATURES offloaded al
            // pool con el area lock BLOQUEANTE solo existe en el jar => ahi es donde puede
            // aparecer el deadlock del pool documentado en `ChunkAreaLock`).
            // Con `orNull`: el -D explicito manda; si no viene, decide el auto-config => DEV == JAR.
            // (El motor OFF en dev se sigue pidiendo con -Dorganellium.motor.enabled=false.)
            providers.systemProperty("organellium.motor.enabled").orNull?.let {
                systemProperty("organellium.motor.enabled", it)
            }
            // P6b/G2: kill-switch de Ferrumius (requisito para el gate end-to-end).
            // [DELTA] (2026-10-18) patron orNull: el default (TRUE) vive en el CODIGO
            // (FerrumiusConfig.init); el getOrElse("false") de antes PISABA ese default.
            providers.systemProperty("ferrumius.enabled").orNull?.let {
                systemProperty("ferrumius.enabled", it)
            }
            providers.systemProperty("organellium.cyt.schedulerDriven").orNull?.let {
                systemProperty("organellium.cyt.schedulerDriven", it)
            }
            providers.systemProperty("organellium.cyt.playerPriority").orNull?.let {
                systemProperty("organellium.cyt.playerPriority", it)
            }
            providers.systemProperty("organellium.cyt.ownScheduling").orNull?.let {
                systemProperty("organellium.cyt.ownScheduling", it)
            }
            providers.systemProperty("organellium.cyt.gpuRouting").orNull?.let {
                systemProperty("organellium.cyt.gpuRouting", it)
            }
            // FIX 2026-09-19 (bug sistemico): flags leidos en Java pero NO reenviados al
            // JVM del juego -> el A/B corria AMBOS lados con el default y reportaba un
            // NEUTRAL espurio. Descubierto con `organellium.cyt.lithiumPalette` (FASE C:
            // el "NEUTRAL" era que el flag nunca llego). Se reenvian SIN default (solo si
            // el usuario los paso) para no alterar el comportamiento por defecto.
            // REGLA: todo flag nuevo `organellium.*` DEBE listarse aqui o no llega.
            listOf(
                "organellium.cyt.lithiumPalette",
                // [DELTA] (2026-10-30) atribucion de llamadas a getChunk (sonda, OFF por defecto).
                "organellium.probe.getchunk",
                "organellium.probe.getchunk.cada",
                "organellium.cyt.intraChunkParallel",
                "organellium.smoothSending",
                "organellium.terrain.opensimplex",
                "organellium.compat.force",
                "organellium.cauce.force",
                "organellium.cauce.cpuTarget",
                "organellium.cauce.heapPressureTarget",
                "organellium.cauce.maxPrefetchDistance",
                "organellium.gpu.colcache",
                // [DELTA] (2026-10-22) SPLINES COMO DATOS (default en el CODIGO = "data";
                // `-Dorganellium.gpu.splines=code` vuelve al arbol emitido como codigo).
                "organellium.gpu.splines",
                // [DELTA] (2026-10-22) MEMOIZACION POR PUNTO (default true en el CODIGO).
                "organellium.gpu.memo",
        // [DELTA] (2026-11-03) `restrict` en los punteros __global del kernel emitido.
        "organellium.gpu.restrict",
        // [DELTA] (2026-11-03) El layout de la memo y el aligerado del arbol (A/B del kernel).
        "organellium.gpu.memo.layout",
        "organellium.gpu.aligerar",
        // [DELTA] (2026-11-03) La especializacion de la hoja del DFCL. (o_-)
        "organellium.gpu.leaf.bake",
                // [DELTA] (2026-10-22) EL CORAZON cableado al enganche (default false; ver
                // docs/plans/pipeline-atascos-2026-10-22.md).
                "organellium.corazon.latido",
                "organellium.corazon.prewarm",
                "organellium.gpu.verify",
                "organellium.gpu.verify.fix",
                "organellium.gpu.syncTable",
                "organellium.gpu.puntosPorHilo",
        "organellium.gpu.region.prewarm",
                "organellium.gpu.region.cache",
                "organellium.gpu.region.inflight",
                "organellium.gpu.region.lookahead",
                "organellium.gpu.cacheDir",
                "organellium.render.programcache",
                "organellium.render.texture_pipeline",
                "organellium.render.texture_pipeline.anisotropic",
                "organellium.render.indirect_draw.indexBufferMb",
                "organellium.render.indirect_draw.initialCapacity",
                "organellium.render.indirect_draw.vertexBufferMb",
                "organellium.logBadVertexConsumers",
                "organellium.mixinTaintEnforceLevel",
                "organellium.parity.phase",
                "organellium.benchmark.regen",
                // [DELTA] (2026-10-18) F1b.1: el costo del CLIENTE (render + mesh) como variable
                // del A/B intercalado. Sin reforward quedan en el daemon de Gradle (bug de clase).
                "organellium.bench.view",
                "organellium.bench.fps",
                // (2026-10-18) preservacion de identidad en mapAll ?????????????????????????????????????????????????????????????????????? mapa por identidad del NoiseChunk.
                // RETIRADOS el mismo dia por techo de llamadas (documentado en MixinPlugin):
                // `organellium.df.hash` (cache de hashCode) y `organellium.df.wrapmap` (salteo del mapa).
                "organellium.df.identity",
                // (2026-10-18) Beardifier por arrays (port MIT de C2ME, adaptado a 1.21.1).
                "organellium.beardifier.fast",
                // (2026-10-18) reduccion de alocaciones en SURFACE/features (port MIT de FastChunkGen).
                "organellium.allocs.reduce",
                // (2026-10-18) cache de celdas cuartales uniformes para el biome getter del SURFACE.
                "organellium.surface.uniformBiome",
                // RETIRADO el mismo dia: `organellium.rng.simple` (los sitios redirigidos son frios:
                // ~50 creaciones de RNG por chunk => ~0,001% del fill). Ver MixinPlugin.
            ).forEach { name ->
                providers.systemProperty(name).orNull?.let { value -> systemProperty(name, value) }
            }
            // [DELTA] (2026-10-31) EL ARNES DEL LOD EN MULTIPLAYER: conectar el cliente al
            // servidor dedicado sin tocar el menu. `-Dorganellium.quickplay.multiplayer=host:puerto`
            // (en el .bat, con el nombre y el valor POR SEPARADO: ver landmine 53/54, el `=` se
            // pierde al cruzar un .bat). (o_-)
            providers.systemProperty("organellium.quickplay.multiplayer").orNull?.let { value ->
                programArguments.add("--quickPlayMultiplayer")
                programArguments.add(value)
            }
        }
        // [DELTA] (2026-10-31) EL SERVIDOR DEDICADO (el arnes del LOD por la red). El mod ahora
        // se carga en LOS DOS LADOS (ver `Organellium.java`), asi que el servidor tiene el coral,
        // el paseador y el sincronizador del LOD. Ver `docs/architecture/sync-multijugador.md`.
        // (o_O)
        create("server") {
            server()
            // [DELTA] (2026-10-31) `--enable-preview` TAMBIEN EN EL SERVIDOR. MEDIDO 31-10: sin
            // el flag, el servidor dedicado reventaba al GENERAR EL MUNDO con
            // "UnsupportedClassVersionError: Preview features are not enabled for
            // team/visceral/organellium/ferrumius/FerrumiusFFM": el modulo `ferrumius` se compila
            // con `--enable-preview` (las clases FFM), asi que la JVM que lo carga tiene que
            // habilitarlo. El cliente lo tenia (linea 329) y el bloque del servidor, que es NUEVO,
            // se le olvido. (x_x)
            jvmArguments.add("--enable-preview")
            // [DELTA] (2026-10-31) EL DIRECTORIO: el mismo `run` del cliente (como el MDK de
            // vanilla): el mundo del servidor queda en `run/world`.
            gameDirectory = project.file("run")
            // [DELTA] (2026-10-31) LOS FLAGS DEL LOD: sin este reenvio el `-D` MUERE en el daemon
            // (L9) y el servidor corre con el default (el LOD apagado) creyendo que esta encendido.
            // Es la TERCERA lista blanca (la del `runClient` y las dos de los gametests): cada
            // zona tiene la suya y un flag que no esta en la zona que corre no llega. (x_x)
            listOf(
                "organellium.light.ladder",
                "organellium.light.field.blur",
                "organellium.chunks.budgetMB",
        "organellium.light.field.sleep",
        "organellium.light.far.bounceSettle",
        "organellium.perfil",
        "organellium.perfil.tironMs",
        "organellium.perfil.cadaMs",
        "organellium.fases.detalle",
        "organellium.cull.log",
        "organellium.cull.cadaMs",
        "organellium.cull.unknownOpen",
        "organellium.cull.directions.limit",
        "organellium.cull.graph.async",
        "organellium.cull.graph.threads",
        "organellium.cull.gpu",
        "organellium.cull.hiz.perFrame",
        "organellium.cull.entities",
        "organellium.cull.be",
        "organellium.cull.be.factor",
        "organellium.cull.shadows",
        "organellium.cull.particles",
        "organellium.cull.particles.budget",
        "organellium.cull.particles.simCap",
        "organellium.cull.shaderpack",
        "organellium.cull.cpuOcclusion",
    "organellium.lod.arena.mb",
                // [DELTA] (2026-10-31) La cobertura MEDIDA (el cull) y los arboles del almacen, en las tres zonas. (o_-)
                "organellium.lod.cull",
                "organellium.lod.cobertura.max",
                // [DELTA] (2026-11-07) La forma graciosa de los arboles, en las TRES zonas. (o_-)
                "organellium.arboles.forma.loca",
                "organellium.paseador",
                "organellium.paseador.radio",
                "organellium.paseador.lote",
                "organellium.paseador.cada",
                "organellium.coral.enabled",
            ).forEach { clave ->
                providers.systemProperty(clave).orNull?.let { value -> systemProperty(clave, value) }
            }
        }
        create("gameTestClient") {
            type = "client"
            // Ferrumius: clases FFM preview requieren el flag en runtime.
            jvmArguments.add("--enable-preview")
            systemProperty("organellium.enableGameTest", "true")
            // [DELTA] (2026-10-30) EL MUNDO NO SE CREABA: sin esta propiedad, el cliente se queda
            // EN EL MENU (el mundo solo se crea cuando `IS_AUTOMATED_TEST_RUN` es true, que es lo
            // que dispara `TestRegistry.onScreenInit` => `createFreshLevel`). Los namespaces
            //Enabled NO bastan: sin el mundo, la suite no corre UN solo test y el cliente se queda
            // en el menu hasta que alguien pulse "Singleplayer" a mano. La tarea que SI lo tenia era
            // `gameTestCiClient`; esta se la ponia, para que la tarea que se llama "gameTestClient"
            // CORRA los tests (que es lo que su nombre promete). (o_o)
            systemProperty("organellium.runAutomatedTests", "true")
            // [DELTA] (2026-10-29) EL BANCO ESTABA VACIO: sin esta propiedad NeoForge registra
            // "Enabled Gametest Namespaces: []" y el cliente se queda EN EL MENU sin correr un solo
            // test. `--gametest` no lo lee nadie ("Completely ignored arguments"), asi que la suite
            // llevaba tiempo sin ejecutarse de verdad. Se reenvia desde la CLI con default.
            systemProperty("neoforge.enabledGameTestNamespaces",
                providers.systemProperty("neoforge.enabledGameTestNamespaces").getOrElse("organellium,ferrumius"))
            // [DELTA] (2026-10-29) Cauce-V en el GAMETEST: sin esto un -D de la CLI muere en el
            // daemon (L9) y el brazo corre el DEFAULT sin avisar (medido: vk.sync=false pese a
            // pasarlo). El propio [cauce] del log es la prueba de que llego.
            listOf(
                "organellium.cauce.vk.sync",
                "organellium.cauce.vk.sync.budgetMs",
                "organellium.cauce.vk.lanes",
                "organellium.cauce.vk.lanes.buildWorkers",
                "organellium.cauce.vk.lanes.sortWorkers",
                "organellium.cauce.vk.lanes.inflightFactor",
                "organellium.cauce.vk.snapshots",
                "organellium.cauce.vk.snapshots.ttlMs",
                "organellium.cauce.vk.snapshots.max",
                "organellium.cauce.vk.upload",
                "organellium.cauce.vk.upload.workers",
                "organellium.cauce.vk.upload.arenaMb",
                "organellium.cauce.vk.upload.joinMs",
                "organellium.cauce.vk.indirectCache",
                "organellium.cauce.vk.log",
                "organellium.render.playerfirst",
                "organellium.render.visibilityUnion",
                "organellium.render.fogocclusion",
                "organellium.render.buildstats",
                "organellium.render.spirvcache",
                "organellium.render.table",
                "organellium.render.table.verify",
                "organellium.render.table.cull",
                "organellium.render.table.draw",
                // [DELTA] (2026-10-29) F5: las tres puertas del cull. Se reenvian SIEMPRE, aunque
                // su default sea apagado: un flag que no llega al brazo muere en el daemon (L9) y
                // el A/B compararia dos veces el mismo camino creyendo que comparo dos.
                "organellium.render.table.occlusion",
                "organellium.render.table.lod",
                "organellium.render.table.cullstats",
                "organellium.render.drawstats",
                // [DELTA] (2026-10-29) G3: el sort de translucidos en GPU se enciende en los gametests
                // igual que la tabla. Si no, la suite correria el camino de CPU y no probaria el nuevo
                // (el agujero L9 de siempre: el brazo que se cree en un camino y corre el otro). (o_o)
                "organellium.render.translucent.sort.gpu",
                "organellium.render.translucent.sort.verify",
                // [DELTA] (2026-10-30) LA NIEBLA: el motor de la niebla en la GPU. Sin esto el -D
                // muere en el daemon (L9) y el gametest corre el DEFAULT (la niebla de vanilla) =>
                // la suite no ejercitaria el pase. (o_o)
                "organellium.fog.pas",
                "organellium.fog.sonda",
                "organellium.fog.inicio",
                "organellium.fog.altura",
                "organellium.fog.ominoso",
                // [DELTA] (2026-10-30) LA REFERENCIA DE LA CAIDA POR ALTURA (0 = el ojo, 1 = la
                // capa). Sin esto en la lista blanca el -D muere en el daemon (L9) y los dos brazos
                // del A/B correrian el mismo look creyendo que comparan dos. (o_o)
                "organellium.fog.capa",
                // [DELTA] (2026-10-30) EL MODO DE DEPURACION de la niebla. Sin esto en la lista
                // blanca el -D muere en el daemon (L9) y el shader NUNCA ve el flag => el modo de
                // depuracion no corre y la captura no dice nada (MEDIDO 30-10: dos horas de
                // capturas a ciegas por un -D que no llego). (o_o)
                "organellium.fog.debug",
                // [DELTA] (2026-10-30) N3-SIMPLE: la fuerza y el alcance de la LUZ que irradia la
                // niebla. Las dos zonas de gametest (esta y la de `gameTestCiClient`) tienen su
                // PROPIA lista blanca: sin esto aqui, el -D muere en el daemon (L9) y el gametest
                // corre la niebla sin luz creyendo que la prueba. (o_o)
                "organellium.fog.luz",
                "organellium.fog.luz.alcance",
                // [DELTA] (2026-10-30) EL CAMINO POR EL GRAFO (las dos zonas de gametest tienen su
                // PROPIA lista blanca: sin esto aqui, el -D muere en el daemon (L9)).
                "organellium.render.grafo",
                // [DELTA] (2026-10-31) LA SONDA DEL FRAME (las dos zonas de gametest tienen su
                // PROPIA lista blanca: sin esto aqui, el -D muere en el daemon (L9)). (o_o)
                "organellium.sonda.frame",
                // [DELTA] (2026-10-31) LA NIEBLA CON MEZCLA (las dos zonas de gametest tienen su
                // PROPIA lista blanca: sin esto aqui, el -D muere en el daemon (L9)). (o_o)
                "organellium.fog.blend",
                // [DELTA] (2026-11-01) EL PERFIL DEL CIELO: tambien en las dos zonas de
                // gametest (cada zona tiene su PROPIA lista blanca: sin esto aqui, el -D muere
                // en el daemon, L9). (o_o)
                "organellium.fog.cielo",
                // [DELTA] (2026-11-01) LAS DENSIDADES DE LAS CAPAS: tambien en las dos zonas de
                // gametest (cada zona tiene su PROPIA lista blanca, L9). (o_o)
                "organellium.fog.densidad",
                "organellium.fog.densidad2",
                // [DELTA] (2026-11-01) FASE 3: LA DISPERSION SOLAR (tambien en las dos zonas de
                // gametest: cada zona tiene su PROPIA lista blanca, L9). (o_o)
                "organellium.fog.sol",
                // [DELTA] (2026-10-31) LA PROFUNDIDAD EN SITIO (escalon 1b): las dos zonas de
                // gametest tienen su PROPIA lista blanca: sin esto aqui, el -D muere en el daemon
                // (L9). (o_o)
                "organellium.fog.depthDirect",
                // [DELTA] (2026-10-30, GOSPLAN A3) EL PASEADOR, tambien en las listas de gametest:
                // las tres zonas son independientes (N22) y un flag puesto solo en la de `runClient`
                // no llega aqui. (o_o)
                "organellium.paseador",
                "organellium.paseador.radio",
                "organellium.paseador.lote",
                "organellium.paseador.cada",
                "organellium.light.ladder",
                "organellium.light.field.blur",
                "organellium.chunks.budgetMB",
        "organellium.light.field.sleep",
        "organellium.light.far.bounceSettle",
        "organellium.perfil",
        "organellium.perfil.tironMs",
        "organellium.perfil.cadaMs",
        "organellium.fases.detalle",
        "organellium.cull.log",
        "organellium.cull.cadaMs",
        "organellium.cull.unknownOpen",
        "organellium.cull.directions.limit",
        "organellium.cull.graph.async",
        "organellium.cull.graph.threads",
        "organellium.cull.gpu",
        "organellium.cull.hiz.perFrame",
        "organellium.cull.entities",
        "organellium.cull.be",
        "organellium.cull.be.factor",
        "organellium.cull.shadows",
        "organellium.cull.particles",
        "organellium.cull.particles.budget",
        "organellium.cull.particles.simCap",
        "organellium.cull.shaderpack",
        "organellium.cull.cpuOcclusion",
    "organellium.lod.arena.mb",
                // [DELTA] (2026-10-31) La cobertura MEDIDA (el cull) y los arboles del almacen, en las tres zonas. (o_-)
                "organellium.lod.cull",
                "organellium.lod.cobertura.max",
                // [DELTA] (2026-11-07) La forma graciosa de los arboles, en las TRES zonas. (o_-)
                "organellium.arboles.forma.loca",
                // [DELTA] (2026-10-31) El banco de dano del mundo, en las tres zonas. (o_-)
                "organellium.dano",
                "organellium.dano.cada",
                "organellium.dano.lado",
                "organellium.dano.paso"
            ).forEach { key ->
                providers.systemProperty(key).orNull?.let { systemProperty(key, it) }
            }
            // [DELTA] (2026-10-30, G0) LA ATRIBUCION POR METODO, tambien aqui: las tres zonas son
            // independientes (N22) y un flag puesto solo en la de `runClient` no llega a los
            // gametests. (o_-)
            listOf(
                "organellium.g0",
                "organellium.g0.cada",
                // [DELTA] (2026-11-11) El kill-switch de los ruidos en VRAM (ON por defecto desde
                // hoy): sin esta linea un gametest no podria APAGARLO (N22), y con el camino
                // puesto su fallo se ve como un WARN, no como un flag sin efecto. (o_-)
                "organellium.reglas.ruidos.vram"
            ).forEach { key ->
                providers.systemProperty(key).orNull?.let { systemProperty(key, it) }
            }
            // [DELTA] (2026-10-30) LA NIEBLA EN LOS GAMETESTS: el motor ENCENDIDO por defecto (igual
            // que la tabla y el sort): apagado, la suite probaria el camino viejo y el pase de la
            // niebla no se recorreria NI una vez. Y el fallo degrada a "frame sin niebla" (la red de
            // seguridad), no a un crash: la suite lo ve igual. (o_o)
            systemProperty("organellium.fog.pas",
                providers.systemProperty("organellium.fog.pas").getOrElse("true"))
            systemProperty("organellium.fog.sonda",
                providers.systemProperty("organellium.fog.sonda").getOrElse("true"))
            // [DELTA] (2026-10-29) F4: el CI ENCIENDE la tabla en VRAM. Con la bandera apagada el
            // gametest no ejercitaria el SSBO y su comprobacion por lectura de vuelta no probaria
            // nada; con default true AQUI (y false en el codigo), la suite es el banco del
            // mecanismo y el juego sigue sin pagar nada. (o_o)
            systemProperty("organellium.render.table",
                providers.systemProperty("organellium.render.table").getOrElse("true"))
            // [DELTA] (2026-10-29) F4-A: y el CULL de computo, para que la suite recorra el empalme
            // (dispatch + barrera + draw) en cada corrida. Si el empalme estuviera roto, las
            // capturas de los gametests saldrian sin geometria. (o_o)
            systemProperty("organellium.render.table.cull",
                providers.systemProperty("organellium.render.table.cull").getOrElse("true"))
            // [DELTA] (2026-10-29) F4-B: el dibujo leyendo la tabla y el contador de la GPU, tambien
            // en cada corrida del CI: si el kernel o el IndirectCount estuvieran mal, las capturas
            // de los gametests saldrian sin geometria. (o_o)
            systemProperty("organellium.render.table.draw",
                providers.systemProperty("organellium.render.table.draw").getOrElse("false"))
            // [DELTA] (2026-10-29) G3: y el sort de translucidos en GPU, tambien encendido en la
            // suite: es la unica forma de que el despacho de computo y su verificacion se recorran en
            // cada corrida (apagado, la suite probaria solo el camino de CPU). (o_o)
            systemProperty("organellium.render.translucent.sort.gpu",
                providers.systemProperty("organellium.render.translucent.sort.gpu").getOrElse("true"))
            // P6 (2026-10-05): sin estos systemProperty el flag se queda en el daemon de
            // Gradle y el gametest prueba el DEFAULT (mismo bug que los 23 flags).
            systemProperty("organellium.scheduler", providers.systemProperty("organellium.scheduler").getOrElse("false"))
        // F2 (ADR 0012): orden por CRITICIDAD en la cola del LayerScheduler
        // (capa ASC primero = servir la banda-ahead de SS que todos esperan).
        systemProperty("organellium.scheduler.critical", providers.systemProperty("organellium.scheduler.critical").getOrElse("false"))
        // [DELTA] 2026-10-21 - LA VALVULA (F1 del Corazon): el SS en sombra => el SR ya no
        // espera al status SS de los 17x17 vecinos => la OLA (radio 8) se rompe.
        // Default OFF (vive en el codigo) => patron orNull.
        providers.systemProperty("organellium.corazon.valvula").orNull?.let {
            systemProperty("organellium.corazon.valvula", it)
        }
        // [DELTA] 2026-10-21 - EL CORAZON (ADR 0016): la continuacion de la tarea vuelve al
        // SET LOCAL del drain => 0 vueltas a la cola (medido: 8,1 por chunk antes).
        // Default OFF (vive en el codigo) => patron orNull (forzar aqui pisaria el default).
        providers.systemProperty("organellium.scheduler.corazon").orNull?.let {
            systemProperty("organellium.scheduler.corazon", it)
        }
            systemProperty("organellium.motor.enabled", providers.systemProperty("organellium.motor.enabled").getOrElse("false"))
            // P6b/G2: kill-switch de Ferrumius (bug de clase 23 flags: sin esto
            // el A/B y el gametest nunca podrian encender el motor real).
            providers.systemProperty("ferrumius.enabled").orNull?.let {
                systemProperty("ferrumius.enabled", it)
            }
            programArgument("--gametest")
            // [DELTA v10] Los gametests corren sobre el renderer NUEVO (Vulkan), no gl/Embeddium.
            systemProperty("organellium.render.backend",
                providers.systemProperty("organellium.render.backend").getOrElse("vulkan"))
            ideName = "Run Game Tests (Client)"
        }
        create("gameTestCiClient") {
            type = "client"
            // Ferrumius: clases FFM preview requieren el flag en runtime.
            jvmArguments.add("--enable-preview")
            systemProperty("organellium.enableGameTest", "true")
            systemProperty("organellium.runAutomatedTests", "true")
            // [DELTA] (2026-10-29) mismo agujero que en gameTestClient: sin namespaces no se
            // registra ni un test. Ver el comentario de alli. (o_o)
            systemProperty("neoforge.enabledGameTestNamespaces",
                providers.systemProperty("neoforge.enabledGameTestNamespaces").getOrElse("organellium,ferrumius"))
            // [DELTA] (2026-10-29) Cauce-V y las sondas de render EN EL CI: mismo agujero L9 que en
            // gameTestClient. Sin esto el brazo corre el DEFAULT y la linea [cauce] lo delata
            // (medido: vk.sync=false pese a pasarlo por CLI). (o_o)
            listOf(
                "organellium.cauce.vk.sync",
                "organellium.cauce.vk.sync.budgetMs",
                "organellium.cauce.vk.lanes",
                "organellium.cauce.vk.lanes.buildWorkers",
                "organellium.cauce.vk.lanes.sortWorkers",
                "organellium.cauce.vk.lanes.inflightFactor",
                "organellium.cauce.vk.snapshots",
                "organellium.cauce.vk.snapshots.ttlMs",
                "organellium.cauce.vk.snapshots.max",
                "organellium.cauce.vk.upload",
                "organellium.cauce.vk.upload.workers",
                "organellium.cauce.vk.upload.arenaMb",
                "organellium.cauce.vk.upload.joinMs",
                "organellium.cauce.vk.indirectCache",
                "organellium.cauce.vk.log",
                "organellium.render.playerfirst",
                "organellium.render.visibilityUnion",
                "organellium.render.fogocclusion",
                "organellium.render.buildstats",
                "organellium.render.spirvcache",
                "organellium.render.table",
                "organellium.render.table.verify",
                "organellium.render.table.cull",
                "organellium.render.table.draw",
                // [DELTA] (2026-10-29) F5: las tres puertas del cull. Se reenvian SIEMPRE, aunque
                // su default sea apagado: un flag que no llega al brazo muere en el daemon (L9) y
                // el A/B compararia dos veces el mismo camino creyendo que comparo dos.
                "organellium.render.table.occlusion",
                "organellium.render.table.lod",
                "organellium.render.table.cullstats",
                "organellium.render.drawstats",
                // [DELTA] (2026-10-29) G3: el sort de translucidos en GPU se enciende en los gametests
                // igual que la tabla. Si no, la suite correria el camino de CPU y no probaria el nuevo
                // (el agujero L9 de siempre: el brazo que se cree en un camino y corre el otro). (o_o)
                "organellium.render.translucent.sort.gpu",
                "organellium.render.translucent.sort.verify",
                // [DELTA] (2026-10-30) LA NIEBLA: el motor de la niebla en la GPU. Sin esto el -D
                // muere en el daemon (L9) y el gametest corre el DEFAULT (la niebla de vanilla) =>
                // la suite no ejercitaria el pase. (o_o)
                "organellium.fog.pas",
                "organellium.fog.sonda",
                "organellium.fog.inicio",
                "organellium.fog.altura",
                "organellium.fog.ominoso",
                // [DELTA] (2026-10-30) LA REFERENCIA DE LA CAIDA POR ALTURA (0 = el ojo, 1 = la
                // capa). Sin esto en la lista blanca el -D muere en el daemon (L9) y los dos brazos
                // del A/B correrian el mismo look creyendo que comparan dos. (o_o)
                "organellium.fog.capa",
                // [DELTA] (2026-10-30) EL MODO DE DEPURACION de la niebla, tambien en la zona RUNS.
                // MEDIDO 30-10: el volcado del UBO salia con `debug=0.0` en el brazo de depuracion
                // => el -D no llego al cliente => el shader NUNCA vio el flag. Sin este flag aqui, la
                // sonda del UBO es ciega (L9). (o_o)
                "organellium.fog.debug",
                // [DELTA] (2026-10-30) N3-SIMPLE: la fuerza y el alcance de la LUZ que irradia la
                // niebla. Las dos zonas de gametest (esta y la de `gameTestCiClient`) tienen su
                // PROPIA lista blanca: sin esto aqui, el -D muere en el daemon (L9) y el gametest
                // corre la niebla sin luz creyendo que la prueba. (o_o)
                "organellium.fog.luz",
                "organellium.fog.luz.alcance",
                // [DELTA] (2026-10-30) EL CAMINO POR EL GRAFO (las dos zonas de gametest tienen su
                // PROPIA lista blanca: sin esto aqui, el -D muere en el daemon (L9)).
                "organellium.render.grafo",
                // [DELTA] (2026-10-31) LA SONDA DEL FRAME (las dos zonas de gametest tienen su
                // PROPIA lista blanca: sin esto aqui, el -D muere en el daemon (L9)). (o_o)
                "organellium.sonda.frame",
                // [DELTA] (2026-10-31) LA NIEBLA CON MEZCLA (las dos zonas de gametest tienen su
                // PROPIA lista blanca: sin esto aqui, el -D muere en el daemon (L9)). (o_o)
                "organellium.fog.blend",
                // [DELTA] (2026-11-01) EL PERFIL DEL CIELO: tambien en las dos zonas de
                // gametest (cada zona tiene su PROPIA lista blanca: sin esto aqui, el -D muere
                // en el daemon, L9). (o_o)
                "organellium.fog.cielo",
                // [DELTA] (2026-11-01) LAS DENSIDADES DE LAS CAPAS: tambien en las dos zonas de
                // gametest (cada zona tiene su PROPIA lista blanca, L9). (o_o)
                "organellium.fog.densidad",
                "organellium.fog.densidad2",
                // [DELTA] (2026-11-01) FASE 3: LA DISPERSION SOLAR (tambien en las dos zonas de
                // gametest: cada zona tiene su PROPIA lista blanca, L9). (o_o)
                "organellium.fog.sol",
                // [DELTA] (2026-10-31) LA PROFUNDIDAD EN SITIO (escalon 1b): las dos zonas de
                // gametest tienen su PROPIA lista blanca: sin esto aqui, el -D muere en el daemon
                // (L9). (o_o)
                "organellium.fog.depthDirect",
                // [DELTA] (2026-10-30, GOSPLAN A3) EL PASEADOR, tambien en las listas de gametest:
                // las tres zonas son independientes (N22) y un flag puesto solo en la de `runClient`
                // no llega aqui. (o_o)
                "organellium.paseador",
                "organellium.paseador.radio",
                "organellium.paseador.lote",
                "organellium.paseador.cada",
                "organellium.light.ladder",
                "organellium.light.field.blur",
                "organellium.chunks.budgetMB",
        "organellium.light.field.sleep",
        "organellium.light.far.bounceSettle",
        "organellium.perfil",
        "organellium.perfil.tironMs",
        "organellium.perfil.cadaMs",
        "organellium.fases.detalle",
        "organellium.cull.log",
        "organellium.cull.cadaMs",
        "organellium.cull.unknownOpen",
        "organellium.cull.directions.limit",
        "organellium.cull.graph.async",
        "organellium.cull.graph.threads",
        "organellium.cull.gpu",
        "organellium.cull.hiz.perFrame",
        "organellium.cull.entities",
        "organellium.cull.be",
        "organellium.cull.be.factor",
        "organellium.cull.shadows",
        "organellium.cull.particles",
        "organellium.cull.particles.budget",
        "organellium.cull.particles.simCap",
        "organellium.cull.shaderpack",
        "organellium.cull.cpuOcclusion",
    "organellium.lod.arena.mb",
                // [DELTA] (2026-10-31) La cobertura MEDIDA (el cull) y los arboles del almacen, en las tres zonas. (o_-)
                "organellium.lod.cull",
                "organellium.lod.cobertura.max",
                // [DELTA] (2026-11-07) La forma graciosa de los arboles, en las TRES zonas. (o_-)
                "organellium.arboles.forma.loca",
                // [DELTA] (2026-10-31) El banco de dano del mundo, en las tres zonas. (o_-)
                "organellium.dano",
                "organellium.dano.cada",
                "organellium.dano.lado",
                "organellium.dano.paso"
            ).forEach { key ->
                providers.systemProperty(key).orNull?.let { systemProperty(key, it) }
            }
            // [DELTA] (2026-10-30, G0) LA ATRIBUCION POR METODO, tambien en el CI: las tres zonas
            // son independientes (N22) y un flag puesto solo en la de `runClient` no llega aqui.
            // (o_-)
            listOf(
                "organellium.g0",
                "organellium.g0.cada",
                // [DELTA] (2026-11-11) El kill-switch de los ruidos en VRAM (ON por defecto desde
                // hoy): sin esta linea un gametest no podria APAGARLO (N22), y con el camino
                // puesto su fallo se ve como un WARN, no como un flag sin efecto. (o_-)
                "organellium.reglas.ruidos.vram"
            ).forEach { key ->
                providers.systemProperty(key).orNull?.let { systemProperty(key, it) }
            }
            // [DELTA] (2026-10-30) LA NIEBLA EN LOS GAMETESTS: el motor ENCENDIDO por defecto en la
            // suite (igual que la tabla y el sort): apagado, la suite probaria el camino viejo y el
            // pase de la niebla no se recorreria NI una vez. Y el fallo degrada a "frame sin niebla"
            // (la red de seguridad), no a un crash: la suite lo ve igual. (o_o)
            systemProperty("organellium.fog.pas",
                providers.systemProperty("organellium.fog.pas").getOrElse("true"))
            // [DELTA] (2026-10-30) Y la SONDA de la niebla, para que el log diga los numeros del
            // frame (vista, inicio, fin, sigma, el factor): sin eso no se puede distinguir "el pase
            // corre" de "el pase no corre y no se nota".
            systemProperty("organellium.fog.sonda",
                providers.systemProperty("organellium.fog.sonda").getOrElse("true"))
            // [DELTA] (2026-10-29) F4: el CI ENCIENDE la tabla en VRAM. Con la bandera apagada el
            // gametest no ejercitaria el SSBO y su comprobacion por lectura de vuelta no probaria
            // nada; con default true AQUI (y false en el codigo), la suite es el banco del
            // mecanismo y el juego sigue sin pagar nada. (o_o)
            systemProperty("organellium.render.table",
                providers.systemProperty("organellium.render.table").getOrElse("true"))
            // [DELTA] (2026-10-29) F4-A: y el CULL de computo, para que la suite recorra el empalme
            // (dispatch + barrera + draw) en cada corrida. Si el empalme estuviera roto, las
            // capturas de los gametests saldrian sin geometria. (o_o)
            systemProperty("organellium.render.table.cull",
                providers.systemProperty("organellium.render.table.cull").getOrElse("true"))
            // [DELTA] (2026-10-29) F4-B: el dibujo leyendo la tabla y el contador de la GPU, tambien
            // en cada corrida del CI: si el kernel o el IndirectCount estuvieran mal, las capturas
            // de los gametests saldrian sin geometria. (o_o)
            systemProperty("organellium.render.table.draw",
                providers.systemProperty("organellium.render.table.draw").getOrElse("false"))
            // [DELTA] (2026-10-29) G3: el sort de translucidos en GPU, ENCENDIDO en la suite. Es la
            // unica forma de que los gametests recorran el despacho de computo, las barreras y el
            // camino de la verificacion en cada corrida; apagado aqui, la suite solo probaria el camino
            // de CPU y el nuevo iria al jugador sin haber pasado por el banco. (o_o)
            systemProperty("organellium.render.translucent.sort.gpu",
                providers.systemProperty("organellium.render.translucent.sort.gpu").getOrElse("true"))
            // [DELTA v10] Los gametests deben correr sobre el renderer NUEVO (Vulkan), no
            // sobre el default gl/Embeddium del reforward. Override de sesion disponible.
            systemProperty("organellium.render.backend",
                providers.systemProperty("organellium.render.backend").getOrElse("vulkan"))
            systemProperty("organellium.debug.clearTrace",
                providers.systemProperty("organellium.debug.clearTrace").getOrElse("false"))
            systemProperty("organellium.debug.transitionTrace",
                providers.systemProperty("organellium.debug.transitionTrace").getOrElse("false"))
            // P6 (2026-10-05): mismos flags que gameTestClient ?????????????????????????????????????????????????????????????????????????????????? el CI es donde corre P6.
            systemProperty("organellium.scheduler", providers.systemProperty("organellium.scheduler").getOrElse("false"))
        // F2 (ADR 0012): orden por CRITICIDAD en la cola del LayerScheduler
        // (capa ASC primero = servir la banda-ahead de SS que todos esperan).
        systemProperty("organellium.scheduler.critical", providers.systemProperty("organellium.scheduler.critical").getOrElse("false"))
        // [DELTA] 2026-10-21 - LA VALVULA (F1 del Corazon): el SS en sombra => el SR ya no
        // espera al status SS de los 17x17 vecinos => la OLA (radio 8) se rompe.
        // Default OFF (vive en el codigo) => patron orNull.
        providers.systemProperty("organellium.corazon.valvula").orNull?.let {
            systemProperty("organellium.corazon.valvula", it)
        }
        // [DELTA] 2026-10-21 - EL CORAZON (ADR 0016): la continuacion de la tarea vuelve al
        // SET LOCAL del drain => 0 vueltas a la cola (medido: 8,1 por chunk antes).
        // Default OFF (vive en el codigo) => patron orNull (forzar aqui pisaria el default).
        providers.systemProperty("organellium.scheduler.corazon").orNull?.let {
            systemProperty("organellium.scheduler.corazon", it)
        }
            systemProperty("organellium.motor.enabled", providers.systemProperty("organellium.motor.enabled").getOrElse("false"))
            providers.systemProperty("ferrumius.enabled").orNull?.let {
                systemProperty("ferrumius.enabled", it)
            }
            // F8.4.D.1: pass through the DFC profile flag via JVM -D so we don't depend
            // on Gradle property propagation (which doesn't reach the child JVM).
            systemProperty("organellium.dfc.profile",
                System.getProperty("organellium.dfc.profile")
                ?: providers.systemProperty("organellium.dfc.profile").getOrElse("false"))
            programArgument("--gametest")
            // Filtro opcional: -Porganellium.testPrefix=<prefix> corre solo los
            // tests cuyo nombre empiece por el prefijo (??????????????????????????????????????????til para validar un test
            // sin que los tests heredados fr??????????????????????????????????????????giles aborten el batch).
            providers.gradleProperty("organellium.testPrefix").orNull?.let { prefix ->
                programArgument("--gameTestPrefix=$prefix")
            }
            // [DELTA] 2026-10-19: EL FILTRO NO FILTRABA NADA. El runner custom (TestRegistry) lee la
            // SYSTEM PROPERTY `organellium.testPrefix`, no el `--gameTestPrefix` de vanilla: el
            // argumento se pasaba pero nadie lo leia => `gametest --filter X` corria los 20 tests.
            // Se reenvia la property (patron orNull: el default vive en el codigo).
            providers.systemProperty("organellium.testPrefix").orNull?.let {
                systemProperty("organellium.testPrefix", it)
            }
            // Y el puente desde la propiedad de GRADLE: el dispatcher (`organellium.ps1`) pasa
            // `-Porganellium.testPrefix=<prefijo>` => sin este puente el `--filter` sigue sin filtrar.
            providers.gradleProperty("organellium.testPrefix").orNull?.let {
                systemProperty("organellium.testPrefix", it)
            }
            // F8.4.D.1: JFR profiling ?????????????????????????????????????????????????????????????????????????????????? activado con -Porganellium.jfr.enabled=true.
            // Los flags se pasan via systemProperty porque el DSL de gameTest no expone jvmArgs.
            providers.gradleProperty("organellium.jfr.enabled").orNull?.let { _ ->
                val jfrFile = project.findProperty("organellium.jfr.file")?.toString() ?: "build/gametest-profile.jfr"
                val jfrDuration = project.findProperty("organellium.jfr.duration")?.toString() ?: "60s"
                val jfrFileAbs = file(jfrFile).absolutePath
                // Activar JFR via system properties (los flags -XX: funcionan como properties en NeoForge)
                systemProperty("jdk.jfr.filename", jfrFileAbs)
                systemProperty("jdk.jfr.duration", jfrDuration)
                // Pasamos los flags JVM via GRADLE_OPTS al daemon ?????????????????????????????????????????????????????????????????????????????????? los -XX: se heredan
                environment("GRADLE_OPTS",
                    "-XX:+UnlockCommercialFeatures -XX:+FlightRecorder " +
                    "-XX:StartFlightRecording=duration=$jfrDuration,filename=$jfrFileAbs,settings=profile " +
                    "-XX:FlightRecorderOptions=stackdepth=256"
                )
            }
        }
    }
}

// [DELTA] 2026-12-03 CRASH DEL PLAYTEST: EL JAR NO LLEVABA LAS CLASES DE LOS SUBPROYECTOS.
// En DEV, `neoForge.mods { sourceSet(...) }` pone cytoplasm/engine/api en el classpath y todo
// arranca; en PRODUCCION el jar empaquetaba SOLO `organellium-neoforge`, asi que el primer uso
// de una clase de esos modulos (`OrganelliumWorkarounds.init()` -> `cytoplasm.Workarounds`)
// moria con NoClassDefFoundError y el cliente salia con codigo 1 SIN crash-report ni stack en
// el log. Medido en el .minecraft del General (03-12 16:15): ultima linea =
// "[Organellium-GraphicsAdapterProbe] Found graphics card" y nada mas. Los tres modulos se
// empaquetan en el MISMO jar (no son mods aparte: no tienen neoforge.mods.toml).
//
// OJO AL COMO: se leen los `sourceSets` de los subproyectos, y con `org.gradle.configureondemand=true`
// un subproyecto solo se evalua cuando se pide: hay que forzarlo ANTES con `evaluationDependsOn`
// (si no, "Project#afterEvaluate cannot be executed in the current context" al resolver dentro de
// la tarea, o "languageVersion is final" al tocarlo antes de que su script lo fije). (x_x)
evaluationDependsOn(":cytoplasm")
evaluationDependsOn(":organellium-engine")
evaluationDependsOn(":organellium-api")
// LAS NATIVES DE LWJGL NO SE ANIDAN COMO JAR: se descomprimen DENTRO del jar.
// Anidarlas como jarJar con el MISMO group:artifact que su jar de clases hace que FML se quede
// con una sola de las dos y el modulo de natives no encuentre a su padre:
// "Module org.lwjgl.vma not found, required by org.lwjgl.vma.natives" (medido 03-12 16:29).
// LWJGL extrae sus .dll del CLASSPATH en la ruta `windows/x64/org/lwjgl/<mod>/<dll>`, asi que
// basta con que esos ficheros esten en el jar. (o_o)
val nativesLWJGL: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
dependencies {
    nativesLWJGL("org.lwjgl:lwjgl-shaderc:3.3.3:natives-windows")
    nativesLWJGL("org.lwjgl:lwjgl-vma:3.3.3:natives-windows")
}
tasks.named<org.gradle.jvm.tasks.Jar>("jar") {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(project(":cytoplasm").sourceSets["main"].output)
    from(project(":organellium-engine").sourceSets["main"].output)
    from(project(":organellium-api").sourceSets["main"].output)
    from(nativesLWJGL.map { zipTree(it) }) {
        exclude("META-INF/**")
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

// Ferrumius Fase 8: compilar librer??????????????????????????????????????????a Rust nativa
// FIX P6b (2026-10-06): la version anterior capturaba `Project`/`rootProject`
// dentro de doLast -> INCOMPATIBLE con el configuration cache de Gradle 8.10
// ("Cannot invoke Build_gradle.file(Object)") y la copia del DLL nunca corria.
// Ahora todo lo que captura la accion son Strings absolutos + java.io.File.
tasks.register<Exec>("buildRustLib") {
    group = "build"
    description = "Compila la librer??????????????????????????????????????????a Rust de Ferrumius"

    val rustDir = rootProject.file("ferrumius/ferrumius-rust").absolutePath
    val releaseDir = "$rustDir${File.separator}target${File.separator}release"
    val nativesDir = file("src/main/resources/natives").absolutePath

    workingDir = File(rustDir)

    // Windows usa cargo.exe directamente
    if (System.getProperty("os.name").lowercase().contains("win")) {
        commandLine("cargo", "build", "--release")
    } else {
        commandLine("./gradlew", "--version") // placeholder, no funciona en Unix
    }

    // Copiar librer??????????????????????????????????????????a nativa a resources/natives/
    doLast {
        val osName = System.getProperty("os.name").lowercase()
        val libFile = when {
            osName.contains("win") -> "ferrumius.dll"
            osName.contains("mac") -> "libferrumius.dylib"
            else -> "libferrumius.so"
        }

        val srcFile = File(releaseDir, libFile)
        if (srcFile.exists()) {
            val dstDir = File(nativesDir)
            dstDir.mkdirs()
            srcFile.copyTo(File(dstDir, libFile), overwrite = true)
            println("Ferrumius native library copied: $libFile")
        } else {
            println("WARNING: Rust library not found at $srcFile")
        }
    }
}

// Compilar Rust antes de compilar Java si hay natives
tasks.named("compileJava") {
    // Solo si el usuario lo pide expl??????????????????????????????????????????citamente
    if (project.hasProperty("ferrumius.rust")) {
        dependsOn("buildRustLib")
    }
}


