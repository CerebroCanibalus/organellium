// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server;

/**
 * Worldgen core configuration (plan v3 "Organellium Core").
 *
 * <p>Sigue el patrón de {@code CauceConfig}: system properties con override en
 * caliente (compatibility manager). Tras el W0 solo sobrevive el patrón de
 * runtime-disable del compatibility manager; los flags del fill propio
 * ({@code fill}, {@code noiseParallel}, {@code parallel}, {@code parallelPhases})
 * murieron con el port funcional de F8.</p>
 *
 * <p>FASE 2.2.X — adds {@code cyt.gpuRouting} flag. Default OFF; safe.
 * When ON, the {@code PhaseRouter} actually submits BIOMES/NOISE work to the
 * Cytoplasm {@link team.visceral.cytoplasm.scheduler.async.AsyncScheduler} in
 * parallel with vanilla execution. Vanilla execution remains the source of
 * truth; Cytoplasm's output is currently telemetry-only (the status wrappers
 * return completed futures with no real upgrade execution). FASE 2.3+ will
 * drive actual upgrades through this path.</p>
 */
public final class EngineConfig {

    private static final boolean FORCE = Boolean.getBoolean("organellium.engine.force");
    /**
     * FASE 2.2.X — GPU routing kill-switch. Default {@code false} → vanilla is
     * the sole worldgen driver (Cytoplasm is pure observation). When
     * {@code true}, Cytoplasm {@code AsyncScheduler.scheduleUpgrade} is
     * invoked on every BIOMES/NOISE upgrade request so the Cytoplasm pipeline
     * runs in parallel with vanilla. FASE 2.3+ will make Cytoplasm the
     * upgrader of record.
     */
    private static final boolean GPU_ROUTING = Boolean.getBoolean("organellium.cyt.gpuRouting");

    private static volatile boolean runtimeDisabled = false;
    /**
     * FASE 2.2.X — runtime GPU routing toggle. Mirrors {@link #GPU_ROUTING}
     * but is mutable so {@code /organellium phase_router on|off} can flip it
     * mid-flight. The startup flag seeds this value on first reference.
     */
    private static volatile boolean runtimeGpuRouting;
    private static volatile boolean runtimeGpuRoutingSeeded = false;

    private EngineConfig() {
    }

    /** Runtime disable from the compatibility manager (overridable with force). */
    public static boolean enabled() {
        return FORCE || !runtimeDisabled;
    }

    public static void setRuntimeDisabled(boolean disabled) {
        EngineConfig.runtimeDisabled = disabled;
    }

    public static boolean isRuntimeDisabled() {
        return runtimeDisabled;
    }

    /**
     * FASE 2.2.X — returns {@code true} iff GPU routing is enabled for the
     * current process. Read order: runtime override (if seeded) > startup flag.
     */
    public static boolean gpuRoutingEnabled() {
        if (!runtimeGpuRoutingSeeded) {
            // Seed once on first read. Synchronized safe via the volatile flag.
            synchronized (EngineConfig.class) {
                if (!runtimeGpuRoutingSeeded) {
                    runtimeGpuRouting = GPU_ROUTING;
                    runtimeGpuRoutingSeeded = true;
                }
            }
        }
        return runtimeGpuRouting;
    }

    /** FASE 2.2.X — flips GPU routing at runtime. Idempotent. */
    public static void setRuntimeGpuRouting(boolean enabled) {
        gpuRoutingEnabled(); // force seed
        runtimeGpuRouting = enabled;
    }

    /** Human-readable status (for /organellium engine status). */
    public static String report() {
        return "force=" + FORCE
                + " | runtimeDisabled=" + runtimeDisabled
                + " | gpuRouting=" + gpuRoutingEnabled()
                        + (runtimeGpuRoutingSeeded ? "(runtime, was -D=" + GPU_ROUTING + ")" : "(startup -D flag)");
    }
}
