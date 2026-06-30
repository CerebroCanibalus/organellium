package team.visceral.organellium.impl.cauce.jobs;

import team.visceral.organellium.impl.Organellium;
import team.visceral.organellium.impl.cauce.CauceOrchestrator;
import team.visceral.organellium.impl.cauce.scheduler.CauceLane;
import team.visceral.organellium.impl.render.chunk.compile.ChunkBuildContext;
import team.visceral.organellium.impl.render.chunk.compile.ChunkBuildOutput;
import team.visceral.organellium.impl.render.chunk.compile.GlobalChunkBuildContext;
import team.visceral.organellium.impl.render.chunk.compile.executor.ChunkJobResult;
import team.visceral.organellium.impl.render.chunk.compile.tasks.ChunkBuilderTask;
import team.visceral.organellium.impl.util.task.CancellationToken;

import java.util.concurrent.ConcurrentLinkedDeque;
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
public final class CauceChunkJobRouter {
    private final CauceOrchestrator orchestrator;
    private final Consumer<ChunkJobResult<ChunkBuildOutput>> resultCollector;

    private final ThreadLocal<ChunkBuildContext> buildContextCache = new ThreadLocal<>();
    private final ConcurrentLinkedDeque<ChunkBuildContext> contextPool = new ConcurrentLinkedDeque<>();

    public CauceChunkJobRouter(CauceOrchestrator orchestrator, Consumer<ChunkJobResult<ChunkBuildOutput>> resultCollector) {
        this.orchestrator = orchestrator;
        this.resultCollector = resultCollector;
    }

    /**
     * Submits a meshing or sort task to the {@code BUILD} lane.
     * The result is delivered asynchronously to {@code resultCollector}.
     */
    public <TASK extends ChunkBuilderTask<ChunkBuildOutput>> void submitBuild(TASK task, long sectionKey, boolean important) {
        var scheduler = this.orchestrator.scheduler();

        try {
            scheduler.submit(CauceLane.BUILD, () -> {
                ChunkBuildContext context = acquireBuildContext();

                try {
                    GlobalChunkBuildContext.bindMainThread(context);

                    var output = task.execute(context, CANCELLATION_NEVER);

                    if (output != null) {
                        this.resultCollector.accept(ChunkJobResult.successfully(output));
                    }
                } catch (Throwable t) {
                    Organellium.logger().error("Cauce build task failed for section {}", sectionKey, t);
                    this.resultCollector.accept(ChunkJobResult.exceptionally(t));
                } finally {
                    GlobalChunkBuildContext.bindMainThread(null);
                    context.cleanup();
                    releaseBuildContext(context);
                }
            });
        } catch (Exception e) {
            // Backpressure: lane saturated. The render thread will retry next frame.
            Organellium.logger().debug("Cauce BUILD lane saturated, dropping task for section {}", sectionKey);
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
        } catch (Exception e) {
            // Saturated: run synchronously as fallback
            commitTask.run();
        }
    }

    private ChunkBuildContext acquireBuildContext() {
        var pooled = this.contextPool.poll();
        if (pooled != null) {
            return pooled;
        }

        var cached = this.buildContextCache.get();
        if (cached != null) {
            return cached;
        }

        var context = new ChunkBuildContext(null, null);
        this.buildContextCache.set(context);
        return context;
    }

    private void releaseBuildContext(ChunkBuildContext context) {
        if (this.contextPool.size() < 8) {
            this.contextPool.offer(context);
        }
    }

    private static final CancellationToken CANCELLATION_NEVER = new CancellationToken() {
        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public void setCancelled() {
            // No-op: tasks routed through Cauce are not individually cancellable yet.
        }
    };
}
