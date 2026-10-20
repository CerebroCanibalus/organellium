// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.worldgen;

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
    /**
     * FASE 2.6 — master motor kill-switch. When ON, the FASE 2.6
     * threading fixes (Mixins in features/worldgen_threading) actively engage:
     * drop prevention, far-tick forgiveness, structure-template thread-safety,
     * generator volatile fields, etc. When OFF, vanilla is the source of truth
     * and no mixin overrides MC behavior. Run /organellium motor on|off to flip.
     *
     * <p><b>[DELTA] 2026-10-20 - EL DEFAULT DEL CODIGO TIENE QUE SER EL DEL AUTO-CONFIG.</b>
     * Decia {@code Boolean.getBoolean(...)} (ausente = FALSE) mientras el auto-config
     * ({@code config/organellium-engine.properties}) lo pone en <b>true</b> (si hay >= 4 nucleos)
     * y lo APLICA en runtime. Con el Gradle inyectando {@code getOrElse("false")} el motor
     * quedaba OFF en DEV y ON en el JAR INSTALADO => <b>el juego que se juega no es el que se
     * midio</b> (y el area con el motor ON = offload de fases + area lock solo existe en el jar).
     * El default vive en el CODIGO y el Gradle solo reenvia con {@code orNull}: asi da igual
     * quien se inicialice primero. Apagarlo: {@code -Dorganellium.motor.enabled=false}.
     * Auditoria: {@code scripts/audit_flag_defaults.py}.</p>
     */
    private static final boolean MOTOR =
            Boolean.parseBoolean(System.getProperty("organellium.motor.enabled", "true"));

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

    /**
     * FASE C real (2026-09-19) — LithiumHashPalette cache. Cache FastUtil
     * frente a vanilla CrudeIncrementalIntIdentityHashBiMap en idFor() de
     * HashMapPalette. Reduce overhead en SURFACE (que llama idFor miles de
     * veces por chunk). Patron lithium. Default OFF (alpha).
     * Activar: {@code -Dorganellium.cyt.lithiumPalette=true}.
     */
    private static final boolean LITHIUM_PALETTE =
            Boolean.getBoolean("organellium.cyt.lithiumPalette");
    private static volatile Boolean runtimeLithiumPalette = null;

    public static boolean lithiumPalette() {
        if (runtimeLithiumPalette != null) {
            return runtimeLithiumPalette;
        }
        return LITHIUM_PALETTE;
    }

    public static void setRuntimeLithiumPalette(Boolean enabled) {
        runtimeLithiumPalette = enabled;
    }

    /**
     * FASE 2.6 — returns {@code true} iff the motor (parallel worldgen driver)
     * is enabled for the current process. When false, ALL FASE 2.6 mixins are
     * no-ops (vanilla is preserved exactly). When true, the threading fixes
     * engage to make Cytoplasm racing safe.
     */
    public static boolean motorEnabled() {
        // Read runtime override if seeded (gametests, /organellium motor on).
        if (runtimeMotorSeeded) {
            return enabled() && runtimeMotor;
        }
        return enabled() && MOTOR;
    }

    /** FASE 2.6 — flips motor at runtime. Idempotent. */
    public static void setRuntimeMotorEnabled(boolean enabled) {
        runtimeMotor = enabled;
        runtimeMotorSeeded = true;
    }

    /**
     * FASE 2.9 — scheduler-driven execution flag. Separate from the FASE 2.8
     * offload to avoid double-execution (both paths would run the same phases).
     * Default OFF; when ON the {@code OrganelliumChunkTaskDriver} drains the
     * Cytoplasm scheduler instead of the simple offload pool.
     */
    private static final boolean SCHEDULER_DRIVEN =
            Boolean.getBoolean("organellium.cyt.schedulerDriven");
    private static volatile Boolean runtimeSchedulerDriven = null;

    public static boolean schedulerDriven() {
        if (runtimeSchedulerDriven != null) {
            return runtimeSchedulerDriven;
        }
        return SCHEDULER_DRIVEN;
    }

    public static void setRuntimeSchedulerDriven(Boolean enabled) {
        runtimeSchedulerDriven = enabled;
    }

    /**
     * ADR 0006 paso 1.2c — OWN SCHEDULING: nuestro scheduler es DUENO del driving
     * loop de generacion (reemplaza el `worldgenMailbox` de un solo hilo). Default
     * OFF; requiere motor ON. La seguridad la da `ChunkAreaLock` (locks por
     * blockStateWriteRadius), asi que se puede paralelizar FEATURES sin race.
     * Activar: {@code -Dorganellium.cyt.ownScheduling=true}.
     */
    private static final boolean OWN_SCHEDULING =
            Boolean.getBoolean("organellium.cyt.ownScheduling");
    private static volatile Boolean runtimeOwnScheduling = null;

    public static boolean ownScheduling() {
        if (runtimeOwnScheduling != null) {
            return runtimeOwnScheduling;
        }
        return OWN_SCHEDULING;
    }

    public static void setRuntimeOwnScheduling(Boolean enabled) {
        runtimeOwnScheduling = enabled;
    }

    /**
     * FASE 2.9.C — player-priority ordering of the scheduler-driven dispatch.
     * Default OFF. A/B real en cliente (ambos ordenes) mostro efecto NEUTRO:
     * el aparente +567% en ready->scheduled era artefacto de orden del harness
     * (gana el que corre primero). Se deja OFF por default; opt-in experimental.
     * When ON, {@code OrganelliumChunkTaskDriver.pump} sorts the
     * claimed (chunk, phase) tasks by squared distance to the nearest player
     * (fallback: distance to origin when no players are present) BEFORE
     * submitting them to the FIFO pool. Multiplayer-first: the chunks a player
     * is actually waiting on get a thread first; the backlog drains behind them.
     * Kill switch: {@code -Dorganellium.cyt.playerPriority=false}.
     *
     * <p>Note: this only reorders the CURRENT tick's batch. A per-task priority
     * queue (jump-ahead on the live queue) is a later iteration.</p>
     */
    private static final boolean PLAYER_PRIORITY =
            Boolean.parseBoolean(System.getProperty("organellium.cyt.playerPriority", "false"));
    private static volatile Boolean runtimePlayerPriority = null;

    public static boolean playerPriority() {
        if (runtimePlayerPriority != null) {
            return runtimePlayerPriority;
        }
        return PLAYER_PRIORITY;
    }

    /** FASE 2.9.C — flips player-priority ordering. Pass {@code null} to reset to the startup flag. */
    public static void setRuntimePlayerPriority(Boolean enabled) {
        runtimePlayerPriority = enabled;
    }

    private static volatile boolean runtimeMotor;
    private static volatile boolean runtimeMotorSeeded = false;

    /** FASE 2.6 — runtime motor status for /organellium motor status. */
    public static boolean isRuntimeMotorEnabled() {
        if (!runtimeMotorSeeded) {
            synchronized (EngineConfig.class) {
                if (!runtimeMotorSeeded) {
                    runtimeMotor = MOTOR;
                    runtimeMotorSeeded = true;
                }
            }
        }
        return runtimeMotor;
    }

    /** Human-readable status (for /organellium engine status). */
    public static String report() {
        return "force=" + FORCE
                + " | runtimeDisabled=" + runtimeDisabled
                + " | gpuRouting=" + gpuRoutingEnabled()
                        + (runtimeGpuRoutingSeeded ? "(runtime, was -D=" + GPU_ROUTING + ")" : "(startup -D flag)")
                + " | schedulerDriven=" + schedulerDriven()
                + " | playerPriority=" + playerPriority();
    }
}
