// [DELTA] Organellium (2026-08-28) - Module: engine
package team.visceral.organellium.engine.workers;

import team.visceral.cytoplasm.scheduler.executor.AsyncTask;
import team.visceral.organellium.engine.scheduler.ChunkTask;

/**
 * FASE 1.F.1 — adapter that wraps a {@link ChunkTask} (engine) as an
 * {@link AsyncTask} (Cytoplasm executor).
 *
 * <p>The executor dispatches by {@link AsyncTask.Lane}; this adapter picks
 * the lane based on the phase name. CPU-bound phases (NOISE, SURFACE,
 * CARVERS, FEATURES, LIGHT) go to the BUILD lane; chunk I/O (vanilla
 * writeToDisk) would go to IO; mesh upload would go to UPLOAD. For the
 * FASE 1.F.1 gate every phase maps to BUILD (default lane) — finer
 * routing lands in FASE 1.F.5.</p>
 *
 * <p>Pure data — no Minecraft dependency. The actual phase execution
 * still goes through the engine's {@link WorldgenWorkerPool.PhaseExecutor},
 * which the bridge wires to vanilla worldgen.</p>
 */
public final class ChunkTaskAdapter implements AsyncTask {

    private final ChunkTask task;
    private final Runnable onComplete;

    public ChunkTaskAdapter(ChunkTask task, Runnable onComplete) {
        this.task = task;
        this.onComplete = onComplete;
    }

    public ChunkTask chunkTask() {
        return task;
    }

    @Override
    public Object key() {
        return task.position().x() + "," + task.position().z() + ":" + task.phase();
    }

    @Override
    public int priority() {
        return task.priority();
    }

    @Override
    public AsyncTask.Lane lane() {
        // FASE 1.F.1: every chunk-phase goes to BUILD lane. Future work
        // (FASE 1.F.5) routes mesh upload to UPLOAD, chunk I/O to IO.
        return AsyncTask.Lane.BUILD;
    }

    @Override
    public void run() throws Exception {
        try {
            // PhaseExecutor.execute() is the engine-side hook. The bridge
            // provides the lambda that actually drives vanilla worldgen.
            // We invoke it indirectly via the onComplete callback so this
            // adapter stays free of Minecraft types.
            if (onComplete != null) {
                onComplete.run();
            }
        } finally {
            // No-op for FASE 1.F.1 — actual phase execution is driven
            // by WorldgenWorkerPool.workerLoop, which the FASE 1.F.5
            // engine integration will replace.
        }
    }

    @Override
    public void reset(Object key, int priority, AsyncTask.Lane lane) {
        // Used by AsyncTaskPool for recycling. For the FASE 1.F.1 gate
        // we create a new adapter per task (no pooling yet).
        throw new UnsupportedOperationException(
                "ChunkTaskAdapter is created per-task in FASE 1.F.1; pooling lands in FASE 1.F.5");
    }
}