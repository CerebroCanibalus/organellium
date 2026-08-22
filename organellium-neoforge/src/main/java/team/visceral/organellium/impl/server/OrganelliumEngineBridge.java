package team.visceral.organellium.impl.server;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.engine.scheduler.ChunkPosition;
import team.visceral.organellium.engine.scheduler.ChunkScheduler;
import team.visceral.organellium.engine.workers.WorldgenWorkerPool;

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
 */
// [DELTA] — plan v3: puente NeoForge en modo observación.
public final class OrganelliumEngineBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("OrganelliumEngineBridge");
    private static final OrganelliumEngineBridge INSTANCE = new OrganelliumEngineBridge();

    private final ChunkScheduler scheduler = new ChunkScheduler();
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
        workerPool = new WorldgenWorkerPool(scheduler, task -> {
            throw new UnsupportedOperationException("drain loop reserved for threading (W2)");
        }, workerCount);
        workersStarted = true;
        LOGGER.info("[Engine] pool de workers listo ({} workers, idle hasta W2)", workerCount);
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
                .append(" | ").append(EngineConfig.report());
        return sb.toString();
    }
}
