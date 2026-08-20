package team.visceral.organellium.impl.server;

import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.engine.random.PositionalRandomFactory;
import team.visceral.organellium.engine.random.XoroshiroRandomSource;
import team.visceral.organellium.engine.scheduler.ChunkPosition;
import team.visceral.organellium.engine.scheduler.ChunkScheduler;
import team.visceral.organellium.engine.workers.WorldgenWorkerPool;
import team.visceral.organellium.impl.mixin.features.server.ChunkStepEngineInvoker;
import team.visceral.organellium.impl.server.bridge.EngineChunkFiller;
import team.visceral.organellium.impl.server.bridge.NoiseChunkCapture;

import java.util.concurrent.CompletableFuture;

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
 * <p><b>Fase 2 (workers paralelos, 2026-08-12)</b>: vanilla 1.21.1 runs ALL
 * worldgen on the server thread (verified against bytecode: the ChunkMap's
 * main/worker "dispatchers" are two named queues of the SAME TaskExecutor).
 * The bridge diverts worker-safe phases ({@code engine.parallelPhases}, default
 * {@code biomes,structure_references}) to the engine worker pool via the
 * {@code ChunkStep.apply} mixin. The future vanilla waits on is completed on
 * the worker; vanilla's {@code .handle(...)} then updates the holder through
 * its thread-safe atomics — transparent to vanilla.</p>
 */
// [DELTA] — F8: puente NeoForge al Engine.
public final class OrganelliumEngineBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("OrganelliumEngineBridge");
    private static final OrganelliumEngineBridge INSTANCE = new OrganelliumEngineBridge();

    private final ChunkScheduler scheduler = new ChunkScheduler();
    private WorldgenWorkerPool workerPool;
    private boolean enabled;
    private boolean workersStarted;
    private volatile boolean parallelEnabled;
    private int scheduledChunks;
    private volatile int activeWorkers;
    private long fillCount;
    private final int workerCount = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);

    private OrganelliumEngineBridge() {
        this.parallelEnabled = EngineConfig.parallelEnabled();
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

    /**
     * Creates the engine worker pool. Fase 2 uses the pool ONLY as an
     * {@link java.util.concurrent.Executor} for diverted phases — the drain loop
     * ({@code WorldgenWorkerPool.start()}) stays reserved for Fase 3
     * (scheduler-driven worldgen).
     */
    public void startWorkers() {
        if (!enabled || workersStarted) {
            return;
        }
        workerPool = new WorldgenWorkerPool(scheduler, task -> {
            throw new UnsupportedOperationException("drain loop reserved for fase 3");
        }, workerCount);
        workersStarted = true;
        LOGGER.info("[Engine] pool de workers listo ({} workers, fase 2: solo Executor)", workerCount);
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

    /**
     * True if the given phase (normalized uppercase, e.g. "BIOMES") should be
     * executed on the engine worker pool instead of the server thread.
     *
     * <p>Phase diversion is OPT-IN ({@code -Dorganellium.engine.parallel=true} or
     * {@code /organellium engine parallel on}): executing vanilla worldgen phases
     * off the server thread is not yet validated (deadlock risk with the main
     * dispatcher — see CHANGELOG). Default: observation only.</p>
     */
    public boolean shouldParallelize(String phase) {
        return enabled && workersStarted && parallelEnabled
                && EngineConfig.enabled() && EngineConfig.isParallelPhase(phase);
    }

    /** Enables/disables phase diversion at runtime (command /organellium engine parallel). */
    public void setParallelEnabled(boolean value) {
        this.parallelEnabled = value;
        LOGGER.info("[Engine] desvío de fases worker-safe {}", value ? "ACTIVADO" : "desactivado");
    }

    public boolean isParallelEnabled() {
        return parallelEnabled;
    }

    /**
     * Diverts one worker-safe phase to the engine pool. Called by
     * {@code ChunkStepEngineMixin} with the exact objects vanilla was about to
     * use. Returns the future vanilla waits on; it completes on the worker.
     */
    public CompletableFuture<ChunkAccess> executePhaseAsync(ChunkStep step, WorldGenContext context,
                                                            StaticCache2D<GenerationChunkHolder> region,
                                                            ChunkAccess chunk) {
        if (workerPool == null) {
            // Should not happen (shouldParallelize guards), but never deadlock.
            return step.apply(context, region, chunk);
        }
        ChunkPosition pos = new ChunkPosition(chunk.getPos().x, chunk.getPos().z);
        String raw = step.targetStatus().getName();
        int colon = raw.indexOf(':');
        String phase = (colon >= 0 ? raw.substring(colon + 1) : raw).toUpperCase(java.util.Locale.ROOT);
        CompletableFuture<ChunkAccess> future = new CompletableFuture<>();
        workerPool.executor().execute(() -> runPhase(step, context, region, chunk, pos, phase, future));
        return future;
    }

    /**
     * F8.4.C — Parallel NOISE phase. Instead of calling {@code step.apply()}
     * (which deadlocks because vanilla's {@code fillFromNoise} uses the main
     * dispatcher), this calls {@link EngineChunkFiller#fill()} directly on the
     * worker pool. The engine fill is pure code — no MC dispatcher needed.
     *
     * <p>Called from {@link team.visceral.organellium.impl.mixin.features.server
     * .NoiseBasedChunkGeneratorMixin} when {@code engine.fill + engine.noiseParallel}
     * are both enabled.</p>
     */
    public CompletableFuture<ChunkAccess> executeNoisePhaseAsync(
            ChunkStep step, WorldGenContext context,
            StaticCache2D<GenerationChunkHolder> region,
            ChunkAccess chunk,
            RandomState randomState, NoiseGeneratorSettings settings,
            PositionalRandomFactory aquiferRandom) {
        if (workerPool == null) {
            if (step != null) {
                return step.apply(context, region, chunk);
            }
            // Should not happen — guard above ensures workerPool != null
            return CompletableFuture.failedFuture(new IllegalStateException("No worker pool"));
        }
        ChunkPosition pos = new ChunkPosition(chunk.getPos().x, chunk.getPos().z);

        CompletableFuture<ChunkAccess> future = new CompletableFuture<>();
        workerPool.executor().execute(() -> {
            activeWorkers++;
            try {
                long t0 = System.nanoTime();
                EngineChunkFiller.fill(chunk, randomState, settings, aquiferRandom);
                long elapsed = System.nanoTime() - t0;

                future.complete(chunk);

                if ((fillCount++ % 200) == 0) {
                    LOGGER.info(String.format("[EngineFill] NOISE parallel: chunk %s done in %.1fms (fill #%d)",
                            chunk.getPos(), elapsed / 1e6, fillCount));
                    EngineChunkFiller.logTimingAndReset();
                }
            } catch (Throwable t) {
                future.completeExceptionally(t);
            } finally {
                activeWorkers--;
            }
        });
        return future;
    }

    private void runPhase(ChunkStep step, WorldGenContext context,
                          StaticCache2D<GenerationChunkHolder> region, ChunkAccess chunk,
                          ChunkPosition pos, String phase,
                          CompletableFuture<ChunkAccess> future) {
        try {
            ((ChunkStepEngineInvoker) (Object) step).organellium$invokeApply(context, region, chunk)
                    .whenComplete((c, ex) -> {
                        if (ex != null) {
                            future.completeExceptionally(ex);
                        } else {
                            future.complete(c);
                        }
                        // Telemetría: reflejar el progreso en el DAG (observador).
                        // markDone lanza si el chunk no está registrado — ignorar.
                        try {
                            scheduler.markPhaseDone(pos, phase);
                        } catch (IllegalArgumentException ignored) {
                            // chunk no registrado en el DAG (telemetría opcional)
                        }
                    });
        } catch (Throwable t) {
            future.completeExceptionally(t);
        }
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
                .append(" | parallel=").append(parallelEnabled)
                .append(" | workers=").append(workersStarted ? workerCount : 0)
                .append(" | chunks_scheduled=").append(scheduledChunks)
                .append(" | engine_tasks=").append(scheduler.taskCount())
                .append(" | engine_chunks=").append(scheduler.chunkCount())
                .append(" | ").append(EngineConfig.report());
        return sb.toString();
    }
}
