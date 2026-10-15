// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.worldgen.cauce.jobs;

import net.minecraft.client.multiplayer.ClientLevel;
import team.visceral.organellium.impl.Organellium;
import team.visceral.organellium.worldgen.cauce.CauceOrchestrator;
import team.visceral.organellium.worldgen.cauce.scheduler.CauceLane;
import team.visceral.organellium.worldgen.cauce.scheduler.CauceLaneExecutor;
import team.visceral.organellium.impl.render.chunk.compile.ChunkBuildContext;
import team.visceral.organellium.impl.render.chunk.compile.ChunkBuildOutput;
import team.visceral.organellium.impl.render.chunk.compile.GlobalChunkBuildContext;
import team.visceral.organellium.impl.render.chunk.compile.executor.ChunkJobResult;
import team.visceral.organellium.impl.render.chunk.compile.tasks.ChunkBuilderTask;
import team.visceral.organellium.impl.render.chunk.vertex.format.ChunkVertexType;
import team.visceral.organellium.impl.util.task.CancellationToken;

import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/**
 * Routes chunk build work through the Cauce scheduler lanes.
 *
 * <p>When Cauce is enabled, mesh/sort tasks are executed on lane {@code BUILD} using
 * per-lane {@link ChunkBuildContext}s. Results are delivered asynchronously to the
 * provided collector, which feeds into {@link team.visceral.organellium.impl.render.chunk.RenderSectionManager#uploadChunks()}.
 * Upload itself remains on the render thread because OpenGL contexts are thread-bound,
 * but post-upload book-keeping can be offloaded to lane {@code COMMIT}.</p>
 */
// Decide qué lane procesa cada job según su tipo/urgencia y lo encola
// en el CauceScheduler.
public final class CauceChunkJobRouter {
    private final ClientLevel world;
    private final ChunkVertexType vertexType;
    private final CauceOrchestrator orchestrator;
    private final Consumer<ChunkJobResult<ChunkBuildOutput>> resultCollector;

    private final ThreadLocal<ChunkBuildContext> buildContextCache = new ThreadLocal<>();

    public CauceChunkJobRouter(ClientLevel world, ChunkVertexType vertexType, CauceOrchestrator orchestrator,
                               Consumer<ChunkJobResult<ChunkBuildOutput>> resultCollector) {
        this.world = world;
        this.vertexType = vertexType;
        this.orchestrator = orchestrator;
        this.resultCollector = resultCollector;
    }

    /**
     * Submits a meshing task to the {@code BUILD} lane.
     * The result is delivered asynchronously to {@code resultCollector}.
     *
     * @param cancellationToken token shared with the owning {@link team.visceral.organellium.impl.render.chunk.RenderSection};
     *                          the worker checks it before starting and during execution to abort early
     * @return {@code true} if the task was accepted, {@code false} if the lane is saturated
     */
    public <TASK extends ChunkBuilderTask<ChunkBuildOutput>> boolean submitBuild(TASK task, long sectionKey, boolean important,
                                                                                 CancellationToken cancellationToken) {
        var scheduler = this.orchestrator.scheduler();
        var priority = important ? CauceLaneExecutor.Priority.IMPORTANT : CauceLaneExecutor.Priority.NORMAL;

        // W8 BACKPRESSURE REAL: el semaphore de admission (capacity=2048) NUNCA se llena
        // (medido: ADMIT rejected=0 en estado estable y bursts). El cuello real es el
        // worker pool (12 hilos × ~60ms/chunk = ~700 chunks/sec). Chequear saturación
        // ANTES de admitir previene que el PriorityBlockingQueue crezca sin control.
        // Threshold = workers * 2 → permite algo de buffering pero limita buildup a ~24 items.
        int workers = scheduler.workers(CauceLane.BUILD);
        int inFlight = scheduler.inFlight(CauceLane.BUILD);
        int saturationThreshold = Math.max(workers * 2, 32);  // al menos 32 para amortiguar

        if (inFlight >= saturationThreshold) {
            // Backpressure real: lane workers saturados. El render thread re-encolará
            // la sección para retry en el siguiente frame.
            return false;
        }

        try {
            scheduler.submit(CauceLane.BUILD, () -> {
                // If the section was invalidated before this worker picked the task up, abort immediately.
                if (cancellationToken.isCancelled()) {
                    return;
                }

                ChunkBuildContext context = acquireBuildContext();

                try {
                    GlobalChunkBuildContext.bindThread(context);

                    var output = task.execute(context, cancellationToken);

                    if (output != null) {
                        this.resultCollector.accept(ChunkJobResult.successfully(output));
                    }
                } catch (Throwable t) {
                    Organellium.logger().error("Cauce build task failed for section {}", sectionKey, t);
                    this.resultCollector.accept(ChunkJobResult.exceptionally(t));
                } finally {
                    GlobalChunkBuildContext.unbindThread();
                    context.cleanup();
                }
            }, priority);

            return true;
        } catch (RejectedExecutionException e) {
            // Backpressure: lane saturated. The render thread will retry next frame.
            Organellium.logger().debug("Cauce BUILD lane saturated, deferring task for section {}", sectionKey);
            return false;
        }
    }

    /**
     * Submits a lightweight commit job to lane {@code COMMIT} after the GPU upload has finished.
     * Used for section metadata updates that can run off the render thread.
     */
    public void submitCommit(Runnable commitTask) {
        var scheduler = this.orchestrator.scheduler();

        try {
            scheduler.submit(CauceLane.COMMIT, () -> {
                try {
                    commitTask.run();
                } catch (Throwable t) {
                    Organellium.logger().error("Cauce commit task failed", t);
                }
            });
        } catch (RejectedExecutionException e) {
            // Saturated: run synchronously as fallback
            commitTask.run();
        }
    }

    private ChunkBuildContext acquireBuildContext() {
        var cached = this.buildContextCache.get();
        if (cached != null) {
            return cached;
        }

        var context = new ChunkBuildContext(this.world, this.vertexType);
        this.buildContextCache.set(context);
        return context;
    }
}
