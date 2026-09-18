// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.cytoplasm.engine.bridge.ChunkPhaseRegistry;
import team.visceral.cytoplasm.engine.bridge.ChunkSystem;
import team.visceral.cytoplasm.scheduler.async.AsyncHolder;
import team.visceral.cytoplasm.scheduler.async.AsyncScheduler;
import team.visceral.cytoplasm.scheduler.concurrent.CheckedThreadLocalRandom;
import team.visceral.cytoplasm.scheduler.observer.VanillaPhaseObserver;
import team.visceral.organellium.engine.scheduler.ChunkPosition;
import team.visceral.organellium.engine.scheduler.ChunkScheduler;
import team.visceral.organellium.engine.workers.WorldgenWorkerPool;
import team.visceral.organellium.impl.server.phase.VanillaBiomesStatus;
import team.visceral.organellium.impl.server.phase.VanillaNoiseStatus;

/**
 * NeoForge bridge for the Organellium worldgen core (plan v3 "Organellium Core")
 * — connects the pure engine (scheduler + workers, no Minecraft) to the real
 * server worldgen in <b>observation mode</b>.
 *
 * <p>The bridge feeds the engine's {@link ChunkScheduler} with the chunks that
 * vanilla already schedules (via {@code ChunkMapSchedulingMixin}) and exposes
 * telemetry — queued chunks, ready tasks, phase progress. It does NOT replace
 * vanilla execution (patrón F7: medir antes de tocar).</p>
 *
 * <p>W0 (2026-08-21): reduced to observation-only after the strategic pivot —
 * the F8 functional fill ({@code EngineChunkFiller} + adapters) was removed.
 * The threading module (W2) will rebuild execution ON this scheduler using the
 * validated async pattern (intercept fillFromNoise, never step.apply).</p>
 *
 * <p>FASE 1.F.2 + 1.F.3: optionally plugs a Cytoplasm {@link AsyncScheduler} for
 * async-aware telemetry. When set, {@link #onChunkScheduled} registers a
 * {@link AsyncHolder} in the scheduler; the bridge can later upgrade it via
 * {@link AsyncScheduler#scheduleUpgrade}. This is observation-only — the
 * scheduler does NOT drive vanilla execution yet (that lands in FASE 1.F.5).</p>
 */
public final class OrganelliumEngineBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("OrganelliumEngineBridge");
    private static final OrganelliumEngineBridge INSTANCE = new OrganelliumEngineBridge();

    private final ChunkScheduler scheduler = new ChunkScheduler();
    /** Optional Cytoplasm async scheduler for FASE 1.F.5 hooks. */
    private AsyncScheduler<ChunkPosition, Integer, Object> asyncScheduler;
    /** FASE 2.1 — Cytoplasm ChunkSystem orchestrator (observation-only by default). */
    private ChunkSystem<ChunkPosition> chunkSystem;
    private WorldgenWorkerPool workerPool;
    private boolean enabled;
    private boolean workersStarted;
    private int scheduledChunks;
    private final int workerCount = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);

    private OrganelliumEngineBridge() {
    }

    public static OrganelliumEngineBridge getInstance() {
        return INSTANCE;
    }

    /** Enables the bridge: starts observing vanilla chunk scheduling. */
    public void enable() {
        if (enabled) {
            return;
        }
        enabled = true;
        // FASE 1.F.5.x — observation-only: also enable the Cytoplasm
        // VanillaPhaseObserver so ChunkStepMixin feeds per-phase nanoseconds.
        // The observer is observation-only — it never executes a phase, never
        // alters vanilla output. Vanilla remains the single source of truth.
        VanillaPhaseObserver.getInstance().enable();
        LOGGER.info("[Engine] puente habilitado - observando worldgen vanilla (Cytoplasm observer ON)");
        // FASE 2.1 plug the Cytoplasm ChunkSystem (observation-only by default).
        // Vanilla execution remains in charge; the system records what order
        // Cytoplasm would choose for telemetry and FASE 2.2+ active scheduling.
        if (chunkSystem == null) {
            chunkSystem = new VanillaChunkSystemImpl();
            LOGGER.info("[Engine] FASE 2.1 ChunkSystem auto-instantiated: VanillaChunkSystemImpl (observation-only)");
        }
        // FASE 2.2: register CytoplasmChunkStatus wrappers for vanilla phases.
        // Each wrapper is observation-only at this point (ChunkPhaseRegistry just
        // catalogs them for telemetry); FASE 2.3+ will drive the upgrade via
        // AsyncScheduler.scheduleUpgrade().
        ChunkPhaseRegistry registry = ChunkPhaseRegistry.getInstance();
        if (registry.size() == 0) {
            registry.register(VanillaBiomesStatus.INSTANCE);
            // FASE 2.2.7: NOISE phase wrapper. Metadata-only at this point;
            // FASE 2.3+ will wire the actual upgrade via AsyncScheduler.
            registry.register(VanillaNoiseStatus.INSTANCE);
            LOGGER.info("[Engine] FASE 2.2 ChunkPhaseRegistry initialized: {} phases ({})",
                    registry.size(), registry.report());
        }
    }

    /** Disables the bridge: stops the worker pool and clears the scheduler. */
    public void disable() {
        if (!enabled) {
            return;
        }
        stopWorkers();
        scheduler.clear();
        scheduledChunks = 0;
        enabled = false;
        // FASE 1.F.5.x — symmetric shutdown: also disable the observer and
        // clear its per-phase samples so a fresh harness run starts clean.
        VanillaPhaseObserver.getInstance().reset();
        VanillaPhaseObserver.getInstance().disable();
        LOGGER.info("[Engine] puente deshabilitado");
        // FASE 2.1 disconnect the ChunkSystem so future enable() rebuilds it.
        if (chunkSystem != null) {
            chunkSystem = null;
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public ChunkScheduler scheduler() {
        return scheduler;
    }

    /**
     * FASE 1.F.3 — installs the Cytoplasm {@link AsyncScheduler} for async-aware
     * telemetry. The bridge registers a holder per chunk on
     * {@link #onChunkScheduled}; callers can later upgrade those holders via
     * {@link AsyncScheduler#scheduleUpgrade}. Pass {@code null} to uninstall.
     */
    public void setAsyncScheduler(AsyncScheduler<ChunkPosition, Integer, Object> asyncScheduler) {
        this.asyncScheduler = asyncScheduler;
        if (asyncScheduler != null) {
            LOGGER.info("[Engine] Cytoplasm async scheduler plugged for telemetry");
        }
    }

    /** Current async scheduler (may be null). */
    public AsyncScheduler<ChunkPosition, Integer, Object> asyncScheduler() {
        return asyncScheduler;
    }

    /**
     * FASE 2.1 — installs the Cytoplasm {@link ChunkSystem} orchestrator. The
     * mixin {@code ChunkMapSchedulingMixin} calls
     * {@link ChunkSystem#orderChunks} from its {@code HEAD} injection to record
     * what order Cytoplasm would choose. Vanilla still executes chunks in its
     * own order; the recorded order is used for telemetry. FASE 2.2+ will
     * switch the system to active mode (where the returned order actually
     * drives scheduling).
     *
     * <p>Idempotent: calling twice replaces the previous system. Pass {@code null}
     * to disable the system (the mixin then short-circuits and does nothing).</p>
     */
    public void setChunkSystem(ChunkSystem<ChunkPosition> chunkSystem) {
        this.chunkSystem = chunkSystem;
        if (chunkSystem != null) {
            LOGGER.info("[Engine] FASE 2.1 ChunkSystem plugged: {} (active={})",
                    chunkSystem.getClass().getSimpleName(), chunkSystem.isActive());
        } else {
            LOGGER.info("[Engine] FASE 2.1 ChunkSystem unplugged");
        }
    }

    /** Current ChunkSystem (may be null). */
    public ChunkSystem<ChunkPosition> chunkSystem() {
        return chunkSystem;
    }

    /**
     * Called by the {@code ChunkMapSchedulingMixin} when vanilla schedules a
     * chunk for generation. Registers it in the engine DAG for telemetry and
     * future priority decisions (VERTIGO).
     */
    public void onChunkScheduled(int chunkX, int chunkZ) {
        if (!enabled) {
            return;
        }
        ChunkPosition pos = new ChunkPosition(chunkX, chunkZ);
        // Priority: distance to (0,0) as a proxy until the player position is wired.
        int priority = Math.abs(chunkX) + Math.abs(chunkZ);
        scheduler.registerChunk(pos, priority);
        // FASE 1.F.2: also register in Cytoplasm AsyncScheduler for async tracking.
        if (asyncScheduler != null) {
            asyncScheduler.getOrCreate(pos, null);
        }
        scheduledChunks++;
    }

    /**
     * Creates the engine worker pool (idle). The drain loop stays reserved for
     * the threading module (W2) — today the pool exists so telemetry can report
     * capacity and W2 has a warm path.
     */
    public void startWorkers() {
        if (!enabled || workersStarted) {
            return;
        }
        // FASE 2.9 — el PhaseExecutor ahora ejecuta fases REALES via el
        // contexto capturado (ChunkStepContextRegistry). El driver
        // OrganelliumChunkTaskDriver drena el scheduler hacia este pool.
        workerPool = new WorldgenWorkerPool(scheduler,
                OrganelliumPhaseExecutor.getInstance(), workerCount);
        workersStarted = true;
        LOGGER.info("[Engine] pool de workers listo ({} workers, FASE 2.9 executor real)", workerCount);
        // FASE 2.9 — estado efectivo de flags en ESTE JVM. Sin esto no se puede
        // saber si un -D llego al juego (leccion B15: el flag se pierde en el fork
        // si build.gradle.kts no lo reenvia con systemProperty).
        LOGGER.info("[Engine] flags efectivos: motor={} schedulerDriven={} playerPriority={} gpuRouting={}",
                EngineConfig.motorEnabled(), EngineConfig.schedulerDriven(),
                EngineConfig.playerPriority(), EngineConfig.gpuRoutingEnabled());
    }

    /** FASE 2.9 — expone el worker pool al driver y a la telemetria. */
    public WorldgenWorkerPool workerPool() {
        return workerPool;
    }

    public void stopWorkers() {
        if (workerPool != null) {
            workerPool.stop();
            workerPool = null;
        }
        workersStarted = false;
    }

    public boolean areWorkersStarted() {
        return workersStarted;
    }

    public int scheduledChunks() {
        return scheduledChunks;
    }

    public int workerCount() {
        return workerCount;
    }

    /** Status report for /organellium engine status. */
    public String report() {
        StringBuilder sb = new StringBuilder();
        sb.append("enabled=").append(enabled)
                .append(" | mode=observacion (plan v3)")
                .append(" | workers=").append(workersStarted ? workerCount : 0)
                .append(" | chunks_scheduled=").append(scheduledChunks)
                .append(" | engine_tasks=").append(scheduler.taskCount())
                .append(" | engine_chunks=").append(scheduler.chunkCount())
                .append(" | async_scheduler=").append(asyncScheduler != null ? "plugged" : "none")
                .append(" | cytoplasm_observer=")
                .append(VanillaPhaseObserver.getInstance().isEnabled()
                        ? "on(" + VanillaPhaseObserver.getInstance().phaseCount() + " phases)"
                        : "off")
                .append(" | chunk_system=")
                .append(chunkSystem != null
                        ? (chunkSystem.isActive() ? "active" : "observation")
                        : "off")
                .append(" | thread_check=")
                .append(CheckedThreadLocalRandom.getInstance().isEnabled() ? "on" : "off")
                .append(" | thread_safe_threads=")
                .append(CheckedThreadLocalRandom.getInstance().safeThreadCount())
                .append(" | ").append(EngineConfig.report());
        return sb.toString();
    }
}
