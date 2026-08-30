// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.executor;

/**
 * A unit of work that the {@link PriorityExecutorPool} can schedule.
 *
 * <p>The task carries its own identity (the {@link #key()}) for routing
 * and bookkeeping, a numeric {@link #priority()} for ordering, and a
 * {@link Lane} for selecting which worker pool dispatches it.</p>
 *
 * <p>Tasks are pooled by {@link AsyncTaskPool} so the executor never
 * allocates a new object on the hot path. Implementations should keep
 * all state inside the task body so {@link #reset(Object, int, Lane)}
 * fully re-initialises a recycled instance.</p>
 */
public interface AsyncTask {

    /**
     * A logical execution channel. Lanes are independent: a BUILD lane
     * worker never steals work from a UPLOAD lane (different priorities,
     * different lock domains).
     */
    enum Lane {
        /** CPU-bound chunk generation, noise, features. Highest throughput. */
        BUILD,
        /** I/O — chunk I/O, snapshot save/load. Limited concurrency. */
        IO,
        /** GPU dispatch — noise batching, OpenCL/CUDA/WGPU tasks. */
        GPU,
        /** Upload — GL buffer uploads, mesh finalisation. Single-threaded. */
        UPLOAD,
        /** Default fallback for tasks without a specific lane. */
        GENERAL
    }

    /**
     * Stable identity for this task (typically the chunk key it operates
     * on). Two tasks with the same key are considered "the same work" for
     * de-duplication purposes.
     */
    Object key();

    /** Higher value = runs first. Negative values are allowed. */
    int priority();

    /** Which lane's worker pool should dispatch this task. */
    Lane lane();

    /** Execute the task. Exceptions propagate to the worker for logging. */
    void run() throws Exception;

    /**
     * Reset this task for reuse from an {@link AsyncTaskPool}. Called by
     * the pool when recycling the task back into the free list.
     */
    void reset(Object key, int priority, Lane lane);

    /**
     * A no-op task used by tests as a placeholder. Never executed; calling
     * {@link #run()} throws.
     */
    AsyncTask NOOP = new AsyncTask() {
        @Override
        public Object key() {
            return "noop";
        }

        @Override
        public int priority() {
            return 0;
        }

        @Override
        public Lane lane() {
            return Lane.GENERAL;
        }

        @Override
        public void run() {
            throw new UnsupportedOperationException("NOOP task");
        }

        @Override
        public void reset(Object key, int priority, Lane lane) {
            // no state to reset
        }
    };
}