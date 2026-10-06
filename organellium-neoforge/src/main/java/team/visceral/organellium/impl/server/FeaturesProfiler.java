// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;

/**
 * Micro-profiler de FEATURES (W-S4, plan v3 "ORGANELLIUM CORE").
 *
 * <p>Pregunta que responde: ¿qué feature concreta consume más tiempo en
 * {@code ChunkGeneratorFeatures.generateFeatures}? El veredicto decide si
 * atacar OreFeature (alto volumen, simple), TreeFeature (complejo), u
 * otra. Sin profiler vamos CIEGOS — Lithium/C2ME/Noisium，各自 atacan
 * distintas features, no sabemos cuál es nuestro #1 cuello.</p>
 *
 * <p>Mecanismo: sampling estilo async-profiler del server/worker threads
 * cada N ms. Para cada muestra cuyo stack contenga {@code generateFeatures}
 * o marcadores de feature place, cuenta marcadores por substring. Top
 * frames para ground truth. Contadores se resetean en cada dump → cada
 * línea del log muestra la ventana reciente, no el acumulado.</p>
 *
 * <p>Activación: {@code -Dorganellium.profile.features=true}. Arranca en
 * el primer tick del server. Compatible con threading pool (Worker-Main-N
 * también muestreado).</p>
 */
public final class FeaturesProfiler {
    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/FeaturesProfiler");
    private static final FeaturesProfiler INSTANCE = new FeaturesProfiler();

    private static final long SAMPLE_INTERVAL_MS = 5;
    private static final int DUMP_EVERY_REPORTS = 6;  // ~30s @ 20 TPS

    /**
     * Marcadores por substring. Features concretas del overworld que más
     * cuestan según análisis estático (registros de vanilla 1.21.1).
     * Si una feature NO aparece en top → no es cuello, descartarla.
     */
    private static final String[] MARKERS = {
            // Entry points
            "generateFeatures",
            "PlacedFeature.place",
            "ConfiguredFeature.place",
            "Feature.place",

            // Feature types específicos del overworld
            "OreFeature",                    // alto volumen, simple (cobre/hierro/carbón/...)
            "TreeFeature",                    // común, estructura compleja
            "RandomPatchFeature",             // vegetación (grass, flowers)
            "BlockPileFeature",               // pilas de bloque
            "DungeonsFeature",                // dungeons
            "FossilFeature",                  // fósiles (raro)
            "SpringFeature",                  // agua/lava springs
            "BlockBlobFeature",               // blobs (block-state)
            "DiskFeature",                    // disks de arena/grava
            "GeodeFeature",                   // geodas (deepslate)
            "DripstoneClusterFeature",        // clusters
            "SimpleBlockFeature",             // bloques sueltos
            "IceFeature",                     // ice spikes
            "SnowFeature",                    // snow layer

            // --- R0 Ribosoma (ADR 0010): atribucion dentro de Ore + H2/H3 ---
            "OreFeature.doPlace",             // cuerpo de la veta (prune+scatter+bulk)
            "OreFeature.place",               // seleccion de target + heightmap scan
            "OreFeature.canPlaceOre",         // predicate de targets + vecindad
            "BulkSectionAccess",              // fetch de seccion (getSection/getBlockState)
            "ensureCanWrite",                 // bounds de escritura (WorldGenRegion)
            "Heightmap",                      // scan de heightmap WG en OreFeature.place
            "placeWithContext",               // H2: el pipeline de Streams por feature
            "WorldGenRegion.getChunk",        // H3: acceso a chunks del region

            // Sub-operaciones (Lithium-style targets)
            "setBlockState",                  // escrituras finales
            "getBlockState",                  // lecturas
            "BiomeResolver",                  // biome sampling
            "DensityFunction.sample",         // density functions usadas por features
    };

    private final Object lock = new Object();
    private Thread serverThread;
    private volatile boolean running;

    private long windowSamples;
    private long insideFeatures;
    private final Map<String, Long> markerCounts = new LinkedHashMap<>();
    private final Map<String, Long> topFrames = new LinkedHashMap<>();
    /** Diagnóstico: top frames GLOBALES sin filtro. */
    private final Map<String, Long> globalTopFrames = new LinkedHashMap<>();
    /** Ground truth: hilos muestreados + hits de features por hilo. */
    private final Set<String> threadNames = new HashSet<>();
    private final Map<String, Long> featuresThreadHits = new LinkedHashMap<>();
    private long generateFeaturesAnyThread;

    private int reportsSinceDump;

    private FeaturesProfiler() {
    }

    public static FeaturesProfiler getInstance() {
        return INSTANCE;
    }

    /**
     * Arranca el sampler contra el server thread (idempotente).
     * Llamar desde ServerTickEvent.Pre.
     */
    public void ensureStarted(Thread currentServerThread) {
        if (!Boolean.getBoolean("organellium.profile.features")) {
            return;
        }
        synchronized (lock) {
            if (running) {
                return;
            }
            this.serverThread = currentServerThread;
            this.running = true;
            Thread t = new Thread(this::sampleLoop, "organellium-features-profiler");
            t.setDaemon(true);
            t.start();
            LOGGER.info("[FeaturesProfile] Sampler iniciado (interval={}ms) — activado por -Dorganellium.profile.features=true",
                    SAMPLE_INTERVAL_MS);
        }
    }

    private void sampleLoop() {
        while (running) {
            long start = System.nanoTime();
            try {
                // Mismo patrón que SurfaceProfiler: muestrear TODOS los hilos
                // relevantes (no solo server — features puede correr en workers).
                for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
                    String name = e.getKey().getName();
                    if (name.equals("Server thread") || name.equals("worldgen")
                            || name.startsWith("Worker-Main-") || name.startsWith("ForkJoinPool")
                            || name.startsWith("organellium-worldgen-")) {
                        consume(name, e.getValue());
                    }
                }
            } catch (Throwable ignored) {
            }
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            long sleepMs = Math.max(1, SAMPLE_INTERVAL_MS - elapsedMs);
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void consume(String threadName, StackTraceElement[] stack) {
        synchronized (lock) {
            windowSamples++;
            threadNames.add(threadName);

            // Ground truth: ¿aparece generateFeatures EN CUALQUIER lado?
            for (StackTraceElement el : stack) {
                String fname = el.getClassName() + "." + el.getMethodName();
                if (fname.contains("generateFeatures")) {
                    generateFeaturesAnyThread++;
                    featuresThreadHits.merge(threadName, 1L, Long::sum);
                    break;
                }
            }

            // Diagnóstico global: frame más profundo de MC/worldgen sin filtro.
            for (int i = 0; i < Math.min(stack.length, 25); i++) {
                String cn = stack[i].getClassName();
                if (cn.startsWith("net.minecraft") || cn.startsWith("team.visceral")) {
                    globalTopFrames.merge(cn + "." + stack[i].getMethodName(), 1L, Long::sum);
                    break;
                }
            }

            boolean inside = false;
            for (StackTraceElement el : stack) {
                if (el.getMethodName().equals("generateFeatures")) {
                    inside = true;
                    break;
                }
            }
            if (!inside) {
                return;
            }
            insideFeatures++;

            String[] frames = new String[stack.length];
            for (int i = 0; i < stack.length; i++) {
                frames[i] = stack[i].getClassName() + "." + stack[i].getMethodName();
            }
            for (String marker : MARKERS) {
                for (String f : frames) {
                    if (f.contains(marker)) {
                        markerCounts.merge(marker, 1L, Long::sum);
                        break;
                    }
                }
            }

            // Frames crudos más frecuentes (ground truth).
            int limit = Math.min(frames.length, 12);
            for (int i = 0; i < limit; i++) {
                topFrames.merge(frames[i], 1L, Long::sum);
            }
        }
    }

    /**
     * Dump legible de la ventana actual + reset. Llamado desde el harness.
     */
    public void tickReportWindow() {
        synchronized (lock) {
            reportsSinceDump++;
            if (reportsSinceDump < DUMP_EVERY_REPORTS) {
                return;
            }
            reportsSinceDump = 0;
            dumpAndResetLocked();
        }
    }

    private void dumpAndResetLocked() {
        if (windowSamples == 0) {
            LOGGER.info("[FeaturesProfile] ventana sin muestras");
            return;
        }
        if (insideFeatures == 0) {
            StringBuilder diag = new StringBuilder(String.format(Locale.ROOT,
                    "%n========== FEATURES MICRO-PROFILE — DIAGNOSTICO (generateFeatures NO visto) ==========%n"));
            diag.append(String.format(Locale.ROOT, "samples=%d | dentro de generateFeatures=0%n", windowSamples));
            diag.append(String.format(Locale.ROOT, "hilos muestreados: %s%n", threadNames));
            diag.append(String.format(Locale.ROOT, "frames generateFeatures en cualquier hilo: %d%n", generateFeaturesAnyThread));
            if (!featuresThreadHits.isEmpty()) {
                diag.append(String.format(Locale.ROOT, "hits por hilo: %s%n", featuresThreadHits));
            }
            diag.append("-- Top frames globales del server thread --\n");
            globalTopFrames.entrySet().stream()
                    .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                    .limit(12)
                    .forEach(e -> diag.append(String.format(Locale.ROOT, "  %6d (%4.1f%%)  %s%n",
                            e.getValue(), e.getValue() * 100.0 / windowSamples, shortFrame(e.getKey()))));
            LOGGER.info("[FeaturesProfile] {}", diag);
            resetLocked();
            return;
        }

        double insidePct = insideFeatures * 100.0 / windowSamples;
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT,
                "%n========== FEATURES MICRO-PROFILE (ventana ≈30s) ==========%n"));
        sb.append(String.format(Locale.ROOT,
                "samples=%d | dentro de generateFeatures=%d (%.1f%% del server thread)%n",
                windowSamples, insideFeatures, insidePct));
        sb.append(String.format("%n-- Marcadores (%% de muestras DENTRO de generateFeatures) --%n"));
        markerCounts.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                .forEach(e -> sb.append(String.format(Locale.ROOT, "  %-38s %6d  (%4.1f%%)%n",
                        e.getKey(), e.getValue(), e.getValue() * 100.0 / insideFeatures)));
        sb.append(String.format("%n-- Top frames crudos (tope del stack, dentro del árbol) --%n"));
        topFrames.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                .limit(15)
                .forEach(e -> sb.append(String.format(Locale.ROOT, "  %6d  %s%n",
                        e.getValue(), shortFrame(e.getKey()))));
        sb.append("==========================================================");
        LOGGER.info("[FeaturesProfile] {}", sb);

        resetLocked();
    }

    private void resetLocked() {
        windowSamples = 0;
        insideFeatures = 0;
        markerCounts.clear();
        topFrames.clear();
        globalTopFrames.clear();
        threadNames.clear();
        featuresThreadHits.clear();
        generateFeaturesAnyThread = 0;
    }

    private static String shortFrame(String frame) {
        return frame
                .replace("net.minecraft.world.level.levelgen.", "MC.")
                .replace("net.minecraft.world.level.chunk.", "MC.chunk.")
                .replace("net.minecraft.world.level.", "MC.level.")
                .replace("team.visceral.organellium.impl.", "ORG.");
    }

    public boolean isRunning() {
        return running;
    }
}
