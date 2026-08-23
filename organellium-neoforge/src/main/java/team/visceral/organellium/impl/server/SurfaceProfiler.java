package team.visceral.organellium.impl.server;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;

/**
 * Micro-profiler de {@code SurfaceSystem.buildSurface} (W2-SURFACE, plan v3).
 *
 * <p>Pregunta que responde: ¿el tiempo de SURFACE va al <b>setup por columna</b>
 * (sampling del surface-depth noise) o al <b>cuerpo del loop-Y</b> (lecturas
 * getBlockState + evaluación de reglas)? El veredicto decide si #1 (extremity
 * bound checking) vale la pena o si el threading (W2) es el camino.</p>
 *
 * <p>Mecanismo: sampling estilo async-profiler del SERVER thread cada N ms.
 * Para cada muestra cuyo stack contenga {@code SurfaceSystem.buildSurface},
 * cuenta marcadores por substring y guarda los frames crudos más frecuentes
 * (ground truth sin adivinar firmas vanilla). Contadores se resetean en cada
 * dump → cada línea del log muestra la ventana reciente, no el acumulado.</p>
 *
 * <p>Activación: {@code -Dorganellium.profile.surface=true} (requiere passthrough
 * en build.gradle.kts — lección B15). Arranca en el primer tick del server.</p>
 */
// [DELTA] — W2-SURFACE: micro-profiler de buildSurface (sampling puro, cero hooks).
public final class SurfaceProfiler {
    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/SurfaceProfiler");
    private static final SurfaceProfiler INSTANCE = new SurfaceProfiler();

    /** Intervalo de muestreo del server thread. */
    private static final long SAMPLE_INTERVAL_MS = 5;
    /** Ventana de dump: igual al ritmo del harness (100 ticks ≈ 5s @ 20 TPS). */
    private static final int DUMP_EVERY_REPORTS = 6;

    /**
     * Marcadores por substring dentro del árbol de buildSurface.
     * P1 post-I1 (2026-08-22): desglose INTERNO de tryApply por tipo de
     * condición — I1 asumió que el bioma dominaba y era falso (ganancia cero).
     * Los frames son className.methodName con clases internas
     * (ej. SurfaceRules$VerticalGradientConditionSource$...compute).
     */
    private static final String[] MARKERS = {
            "SurfaceSystem.buildSurface",
            "tryApply",
            "updateNoiseAndGenerateBaseState",
            "getSurfaceDepth",
            "surfaceDepthNoise",
            "NormalNoise.getValue",
            "ImprovedNoise.getValue",
            "PerlinSimplexNoise.getValue",
            "getBlockState",
            "Heightmap",
            // --- internos de tryApply (P1) ---
            "LazyCondition.test",          // total evaluaciones de condiciones
            "BiomeCondition",              // muestreo de bioma (fiddle)
            "TemperatureHelper",           // coldEnoughToSnow
            "VerticalGradient",            // RandomSource por bloque
            "StoneDepth",                  // profundidad de piedra
            "WaterCondition",              // nivel de agua
            "NoiseThreshold",              // condiciones de ruido
            "HoleCondition",
            "SteepMaterial",
            "AbovePreliminarySurface",
            "StateRule.tryApply",          // reglas terminales (match)
            "setBlockState",               // escritura efectiva
    };

    private final Object lock = new Object();
    private Thread serverThread;
    private volatile boolean running;

    // Ventana actual (reset por dump)
    private long windowSamples;
    private long insideBuildSurface;
    private final Map<String, Long> markerCounts = new LinkedHashMap<>();
    private final Map<String, Long> topFrames = new LinkedHashMap<>();
    /** Diagnóstico: top frames GLOBALES sin filtro (¿qué hace el hilo realmente?). */
    private final Map<String, Long> globalTopFrames = new LinkedHashMap<>();
    /** Ground truth: hilos muestreados + hits de SurfaceSystem por hilo. */
    private final java.util.Set<String> threadNames = new java.util.HashSet<>();
    private final Map<String, Long> surfaceThreadHits = new LinkedHashMap<>();
    private long surfaceSystemAnyThread;

    private int reportsSinceDump;

    private SurfaceProfiler() {
    }

    public static SurfaceProfiler getInstance() {
        return INSTANCE;
    }

    /**
     * Arranca el sampler contra el server thread (idempotente).
     * Llamar desde ServerTickEvent.Pre — ese hilo ES el server thread.
     */
    public void ensureStarted(Thread currentServerThread) {
        if (!Boolean.getBoolean("organellium.profile.surface")) {
            return;
        }
        synchronized (lock) {
            if (running) {
                return;
            }
            this.serverThread = currentServerThread;
            this.running = true;
            Thread t = new Thread(this::sampleLoop, "organellium-surface-profiler");
            t.setDaemon(true);
            t.start();
            LOGGER.info("[SurfaceProfile] Sampler iniciado (interval={}ms) — activado por -Dorganellium.profile.surface=true", SAMPLE_INTERVAL_MS);
        }
    }

    private void sampleLoop() {
        while (running) {
            long start = System.nanoTime();
            try {
                // Hallazgo W2-SURFACE (2026-08-22): buildSurface NO corre en el
                // server thread (que pasa ~50% en waitForTasks) sino en los
                // workers del ForkJoinPool. Muestrear TODOS los hilos relevantes.
                for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
                    String name = e.getKey().getName();
                    // "worldgen" = ProcessorMailbox dedicado de ChunkMap (verificado en
                    // fuentes 1.21.1): TODAS las fases síncronas (SURFACE/CARVERS/
                    // FEATURES) corren ahí en serie — el hallazgo clave del W2.
                    if (name.equals("Server thread") || name.equals("worldgen")
                            || name.startsWith("Worker-Main-") || name.startsWith("ForkJoinPool")) {
                        consume(name, e.getValue());
                    }
                }
            } catch (Throwable ignored) {
                // el hilo puede morir mid-sample; siguiente iteración reintenta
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

            // Ground truth absoluto: ¿aparece SurfaceSystem EN CUALQUIER lado?
            for (StackTraceElement el : stack) {
                if (el.getClassName().contains("SurfaceSystem")) {
                    surfaceSystemAnyThread++;
                    surfaceThreadHits.merge(threadName, 1L, Long::sum);
                    break;
                }
            }

            // Diagnóstico global: frame más profundo de MC/worldgen sin filtro.
            // Responde "¿en qué está el hilo REALLY?" cuando buildSurface no aparece.
            for (int i = 0; i < Math.min(stack.length, 25); i++) {
                String cn = stack[i].getClassName();
                if (cn.startsWith("net.minecraft") || cn.startsWith("team.visceral")) {
                    globalTopFrames.merge(cn + "." + stack[i].getMethodName(), 1L, Long::sum);
                    break;
                }
            }

            boolean inside = false;
            for (StackTraceElement e : stack) {
                if (e.getClassName().endsWith("SurfaceSystem") && e.getMethodName().equals("buildSurface")) {
                    inside = true;
                    break;
                }
            }
            if (!inside) {
                return;
            }
            insideBuildSurface++;

            // Marcadores por substring sobre className.methodName
            String[] frames = new String[stack.length];
            for (int i = 0; i < stack.length; i++) {
                frames[i] = stack[i].getClassName() + "." + stack[i].getMethodName();
            }
            for (String marker : MARKERS) {
                for (String f : frames) {
                    if (f.contains(marker)) {
                        markerCounts.merge(marker, 1L, Long::sum);
                        break; // una muestra cuenta una vez por marcador
                    }
                }
            }

            // Frames crudos más frecuentes (ground truth): solo los 12 más cercanos
            // al tope del stack dentro del árbol (donde vive el costo real).
            int limit = Math.min(frames.length, 12);
            for (int i = 0; i < limit; i++) {
                topFrames.merge(frames[i], 1L, Long::sum);
            }
        }
    }

    /**
     * Dump legible de la ventana actual + reset. Llamado desde el harness
     * cada LOG_INTERVAL_TICKS; imprime cada DUMP_EVERY_REPORTS ventanas
     * (≈30s de datos) para no ensuciar el log.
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
            LOGGER.info("[SurfaceProfile] ventana sin muestras");
            return;
        }
        if (insideBuildSurface == 0) {
            // Diagnóstico: mostrar qué hacía el hilo de verdad.
            StringBuilder diag = new StringBuilder(String.format(Locale.ROOT,
                    "%n========== SURFACE MICRO-PROFILE — DIAGNOSTICO (buildSurface NO visto) ==========%n"));
            diag.append(String.format(Locale.ROOT, "samples=%d | dentro de buildSurface=0%n", windowSamples));
            diag.append(String.format(Locale.ROOT, "hilos muestreados: %s%n", threadNames));
            diag.append(String.format(Locale.ROOT, "frames SurfaceSystem en cualquier hilo: %d%n", surfaceSystemAnyThread));
            if (!surfaceThreadHits.isEmpty()) {
                diag.append(String.format(Locale.ROOT, "hits por hilo: %s%n", surfaceThreadHits));
            }
            diag.append("-- Top frames globales del server thread --%n".formatted());
            globalTopFrames.entrySet().stream()
                    .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                    .limit(12)
                    .forEach(e -> diag.append(String.format(Locale.ROOT, "  %6d (%4.1f%%)  %s%n",
                            e.getValue(), e.getValue() * 100.0 / windowSamples, shortFrame(e.getKey()))));
            LOGGER.info("[SurfaceProfile] {}", diag);
            windowSamples = 0;
            insideBuildSurface = 0;
            markerCounts.clear();
            topFrames.clear();
            globalTopFrames.clear();
            threadNames.clear();
            surfaceThreadHits.clear();
            surfaceSystemAnyThread = 0;
            return;
        }

        double insidePct = insideBuildSurface * 100.0 / windowSamples;
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT,
                "%n========== SURFACE MICRO-PROFILE (ventana ≈30s) ==========%n"));
        sb.append(String.format(Locale.ROOT,
                "samples=%d | dentro de buildSurface=%d (%.1f%% del server thread)%n",
                windowSamples, insideBuildSurface, insidePct));
        sb.append(String.format("%n-- Marcadores (%% de muestras DENTRO de buildSurface) --%n"));
        markerCounts.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                .forEach(e -> sb.append(String.format(Locale.ROOT, "  %-38s %6d  (%4.1f%%)%n",
                        e.getKey(), e.getValue(), e.getValue() * 100.0 / insideBuildSurface)));
        sb.append(String.format("%n-- Top frames crudos (tope del stack, dentro del árbol) --%n"));
        topFrames.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                .limit(15)
                .forEach(e -> sb.append(String.format(Locale.ROOT, "  %6d  %s%n",
                        e.getValue(), shortFrame(e.getKey()))));
        sb.append("==========================================================");
        LOGGER.info("[SurfaceProfile] {}", sb);

        windowSamples = 0;
        insideBuildSurface = 0;
        markerCounts.clear();
        topFrames.clear();
        globalTopFrames.clear();
        threadNames.clear();
        surfaceThreadHits.clear();
        surfaceSystemAnyThread = 0;
    }

    /** Acorta paquetes conocidos para legibilidad. */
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
