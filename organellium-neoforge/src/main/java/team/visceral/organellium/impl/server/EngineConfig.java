package team.visceral.organellium.impl.server;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Engine configuration (F8, fase 2 — workers paralelos).
 *
 * <p>Sigue el patrón de {@code CauceConfig}: system properties con override en
 * caliente (compatibility manager). Flags:</p>
 * <ul>
 *   <li>{@code -Dorganellium.engine.parallel=true} — habilita el desvío de fases
 *       worker-safe al pool del engine. <b>Default FALSE</b>: el desvío real
 *       (ejecutar fases vanilla fuera del server thread) NO está validado con
 *       datos A/B todavía (riesgo de deadlock con el main dispatcher — ver
 *       CHANGELOG). Se activa explícitamente para el run de validación.</li>
 *   <li>{@code -Dorganellium.engine.parallelPhases=biomes,structure_references}
 *       — fases worker-safe que el engine ejecutaría fuera del server thread
 *       cuando el desvío está activo. Default: {@code biomes,structure_references}
 *       (las de menor riesgo; el WorldGenContext compartido tiene RandomState con
 *       caches NO thread-safe, así que noise/surface/light NO se tocan).</li>
 *   <li>{@code -Dorganellium.engine.force=true} — ignora el auto-disable del
 *       compatibility manager.</li>
 * </ul>
 */
// [DELTA] — F8: configuración del puente NeoForge al Engine (fase 2).
public final class EngineConfig {

    private static final String PARALLEL_DEFAULT = "";
    private static final Set<String> PARALLEL_PHASES = parsePhases(
            System.getProperty("organellium.engine.parallelPhases", PARALLEL_DEFAULT));
    private static final boolean PARALLEL = Boolean.getBoolean("organellium.engine.parallel");
    /** OPT-IN: fill chunks with the engine's doFill instead of vanilla's
     *  (F8.3b). Default FALSE — the parity gametest validates before enabling. */
    private static final boolean FILL = Boolean.getBoolean("organellium.engine.fill");
    /** F8.4.C: parallel NOISE phase — submit EngineChunkFiller.fill() to worker pool.
     *  Default FALSE — activate with -Dorganellium.engine.noiseParallel=true. */
    private static final boolean NOISE_PARALLEL = Boolean.getBoolean("organellium.engine.noiseParallel");
    private static final boolean FORCE = Boolean.getBoolean("organellium.engine.force");

    private static volatile boolean runtimeDisabled = false;

    private EngineConfig() {
    }

    private static Set<String> parsePhases(String csv) {
        Set<String> phases = new LinkedHashSet<>();
        for (String s : csv.split(",")) {
            String t = s.trim().toUpperCase(java.util.Locale.ROOT);
            if (!t.isEmpty()) {
                phases.add(t);
            }
        }
        return Collections.unmodifiableSet(phases);
    }

    /** True if the engine may parallelize the given normalized phase (e.g. "BIOMES"). */
    public static boolean isParallelPhase(String phase) {
        return PARALLEL_PHASES.contains(phase);
    }

    /** Immutable set of parallelized phases (normalized uppercase). */
    public static Set<String> parallelPhases() {
        return PARALLEL_PHASES;
    }

    /** Runtime disable from the compatibility manager (overridable with force). */
    public static boolean enabled() {
        return FORCE || !runtimeDisabled;
    }

    /** Whether phase diversion is allowed at all (property; opt-in by default). */
    public static boolean parallelEnabled() {
        return PARALLEL;
    }

    /** Whether the engine should fill chunks (doFill) instead of vanilla
     *  (property; opt-in by default — parity must be validated first). */
    public static boolean fillEnabled() {
        return FILL;
    }

    /** F8.4.C: Whether the NOISE phase should be parallelized via the worker pool.
     *  When true, EngineChunkFiller.fill() runs on a worker thread instead of
     *  the server thread, avoiding the deadlock from step.apply(). */
    public static boolean noiseParallelEnabled() {
        return NOISE_PARALLEL;
    }

    public static void setRuntimeDisabled(boolean disabled) {
        EngineConfig.runtimeDisabled = disabled;
    }

    public static boolean isRuntimeDisabled() {
        return runtimeDisabled;
    }

    /** Human-readable status (for /organellium engine status). */
    public static String report() {
        return "parallel=" + PARALLEL
                + " | parallelPhases=" + String.join(",", PARALLEL_PHASES)
                + " | fill=" + FILL
                + " | noiseParallel=" + NOISE_PARALLEL
                + " | force=" + FORCE
                + " | runtimeDisabled=" + runtimeDisabled;
    }
}
