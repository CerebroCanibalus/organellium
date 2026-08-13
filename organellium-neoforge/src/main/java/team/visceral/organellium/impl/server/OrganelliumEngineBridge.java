package team.visceral.organellium.impl.server;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.engine.scheduler.ChunkPosition;
import team.visceral.organellium.engine.scheduler.ChunkScheduler;
import team.visceral.organellium.engine.workers.WorldgenWorkerPool;

/**
 * NeoForge bridge for the Organellium Engine (F8) — connects the pure engine
 * (scheduler + workers, no Minecraft) to the real server worldgen.
 *
 * <p><b>Fase 1 (observación, sin riesgo)</b>: the bridge feeds the engine's
 * {@link ChunkScheduler} with the chunks that vanilla already schedules (via the
 * {@code ChunkMap.scheduleGenerationTask} mixin) and exposes telemetry — TPS,
 * queued chunks, ready tasks, phase progress. NO replaces vanilla execution; it
 * observes and measures first (patrón de F7: medir antes de tocar).</p>
 *
 * <p><b>Fase 2 (complemento)</b> — decidida con datos: workers del engine procesan
 * fases puras (structure/noise/biomes) en paralelo mientras el main thread espera,
 * via {@link WorldgenWorkerPool}. El puente complementa, nunca reemplaza
 * {@code LightEngine} (riesgo de compat documentado en ENGINE-BENCHMARK.md).</p>
 */
// [DELTA] — F8: puente NeoForge al Engine.
public final class OrganelliumEngineBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("OrganelliumEngineBridge");
    private static final OrganelliumEngineBridge INSTANCE = new OrganelliumEngineBridge();

    private final ChunkScheduler scheduler = new ChunkScheduler();
    private WorldgenWorkerPool workerPool;
    private boolean enabled;
    private boolean workersStarted;
    private int scheduledChunks;
    private int workerCount = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);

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
        LOGGER.info("[Engine] puente habilitado — observando worldgen vanilla");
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
        LOGGER.info("[Engine] puente deshabilitado");
    }

    public boolean isEnabled() {
        return enabled;
    }

    public ChunkScheduler scheduler() {
        return scheduler;
    }

    /**
     * Called by the {@code ChunkMap.scheduleGenerationTask} mixin when vanilla
     * schedules a chunk for generation. Registers it in the engine DAG and, when
     * the worker pool is active, hands the pure phases to the workers.
     */
    public void onChunkScheduled(int chunkX, int chunkZ) {
        if (!enabled) {
            return;
        }
        ChunkPosition pos = new ChunkPosition(chunkX, chunkZ);
        // Priority: distance to (0,0) as a proxy until the player position is wired.
        int priority = Math.abs(chunkX) + Math.abs(chunkZ);
        scheduler.registerChunk(pos, priority);
        scheduledChunks++;
    }

    /** Starts the engine worker pool (Fase 2 — parallel pure phases). */
    public void startWorkers(WorldgenWorkerPool.PhaseExecutor executor) {
        if (!enabled || workersStarted) {
            return;
        }
        workerPool = new WorldgenWorkerPool(scheduler, executor, workerCount);
        workerPool.start();
        workersStarted = true;
        LOGGER.info("[Engine] pool de workers iniciado ({} workers)", workerCount);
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
                .append(" | workers=").append(workersStarted ? workerCount : 0)
                .append(" | chunks_scheduled=").append(scheduledChunks)
                .append(" | engine_tasks=").append(scheduler.taskCount())
                .append(" | engine_chunks=").append(scheduler.chunkCount());
        return sb.toString();
    }
}
