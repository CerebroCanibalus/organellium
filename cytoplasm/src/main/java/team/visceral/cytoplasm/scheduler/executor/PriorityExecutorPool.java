// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.executor;

import java.util.EnumMap;
import java.util.Map;

/**
 * Lane-aware worker pool with per-lane worker counts.
 *
 * <p>Each {@link AsyncTask.Lane} owns a fixed array of {@link AsyncWorker}
 * instances. Tasks are routed to their lane's workers in round-robin
 * order so load is spread evenly. The pool never steals across lanes —
 * a slow GPU task cannot starve BUILD workers.</p>
 *
 * <p>This is the executor that Cytoplasm's {@code AsyncScheduler} will
 * plug into (FASE 1.C). For the FASE 1.B gate we test it standalone with
 * synthetic tasks.</p>
 *
 * <p>Configuration defaults to "lane.workers = max(1, cores / 2)" for
 * BUILD/IO/GPU, and 1 for UPLOAD/GENERAL. Override via the constructor
 * for custom distributions.</p>
 */
public class PriorityExecutorPool {

    private final Map<AsyncTask.Lane, AsyncWorker[]> workers = new EnumMap<>(AsyncTask.Lane.class);
    private final Map<AsyncTask.Lane, int[]> rrCounters = new EnumMap<>(AsyncTask.Lane.class);
    private final String poolName;
    private volatile boolean started;

    public PriorityExecutorPool(String poolName) {
        this.poolName = poolName;
        int cores = Math.max(2, Runtime.getRuntime().availableProcessors());

        // Default worker counts — overridable via the withWorkers builder.
        workers.put(AsyncTask.Lane.BUILD,   createWorkers(poolName + "-BUILD",   Math.max(2, cores)));
        workers.put(AsyncTask.Lane.IO,      createWorkers(poolName + "-IO",      Math.max(1, cores / 2)));
        workers.put(AsyncTask.Lane.GPU,     createWorkers(poolName + "-GPU",     Math.max(1, cores / 4)));
        workers.put(AsyncTask.Lane.UPLOAD,  createWorkers(poolName + "-UPLOAD",  1));
        workers.put(AsyncTask.Lane.GENERAL, createWorkers(poolName + "-GENERAL", Math.max(1, cores / 2)));

        for (AsyncTask.Lane lane : AsyncTask.Lane.values()) {
            rrCounters.put(lane, new int[] { 0 });
        }
    }

    private static AsyncWorker[] createWorkers(String prefix, int count) {
        return createWorkers(prefix, count, false);
    }

    /**
     * FASE 2.0 — creates workers that self-register as worldgen-safe with
     * Cytoplasm's {@code CheckedThreadLocalRandom} when they start. Used by
     * {@code WorldgenWorkerPool} to whitelist drain-loop workers.
     */
    private static AsyncWorker[] createWorkers(String prefix, int count, boolean worldgen) {
        AsyncWorker[] arr = new AsyncWorker[count];
        for (int i = 0; i < count; i++) {
            arr[i] = new AsyncWorker(prefix + "-" + i, worldgen);
        }
        return arr;
    }

    /**
     * Re-creates all workers in all lanes as worldgen-safe. Called by
     * {@code WorldgenWorkerPool} to opt the entire pool into the FASE 2.0
     * thread-safety whitelist. Existing workers are dropped (they had not
     * been started yet because the pool is lazy). Idempotent within a single
     * construction site.
     */
    public PriorityExecutorPool markWorldgen() {
        for (AsyncTask.Lane lane : AsyncTask.Lane.values()) {
            int n = workers.get(lane).length;
            workers.put(lane, createWorkers(this.poolName + "-" + lane.name(), n, true));
            rrCounters.put(lane, new int[] { 0 });
        }
        return this;
    }

    /** Starts all workers in all lanes. Idempotent. */
    public synchronized void start() {
        if (started) {
            return;
        }
        for (AsyncWorker[] lane : workers.values()) {
            for (AsyncWorker w : lane) {
                w.start();
            }
        }
        started = true;
    }

    /**
     * Submits a task. Routes to the lane's workers in round-robin. Returns
     * false if the lane is full or the pool is shutting down.
     */
    public boolean submit(AsyncTask task) {
        if (task == null) {
            return false;
        }
        AsyncWorker[] lane = workers.get(task.lane());
        if (lane == null || lane.length == 0) {
            return false;
        }
        int[] counter = rrCounters.get(task.lane());
        // Round-robin index — not atomic because lane[] is read-only after start(),
        // but we use synchronized-free atomic int to avoid contention.
        int idx;
        synchronized (counter) {
            idx = counter[0] % lane.length;
            counter[0] = (counter[0] + 1) & 0x7fffffff; // wrap-around guard
        }
        return lane[idx].submit(task);
    }

    /** Total queue depth across all workers in all lanes. */
    public int totalQueueDepth() {
        int total = 0;
        for (AsyncWorker[] lane : workers.values()) {
            for (AsyncWorker w : lane) {
                total += w.queueDepth();
            }
        }
        return total;
    }

    /** Workers in the given lane. For tests and metrics. */
    public AsyncWorker[] workersFor(AsyncTask.Lane lane) {
        return workers.get(lane);
    }

    /** Total tasks executed across all workers. */
    public long totalTasksExecuted() {
        long total = 0;
        for (AsyncWorker[] lane : workers.values()) {
            for (AsyncWorker w : lane) {
                total += w.tasksExecuted();
            }
        }
        return total;
    }

    /** Signals all workers to shut down after draining their queues. */
    public synchronized void shutdown() {
        for (AsyncWorker[] lane : workers.values()) {
            for (AsyncWorker w : lane) {
                w.shutdown();
            }
        }
    }

    /** True after {@link #shutdown()} has been called. */
    public boolean isShuttingDown() {
        for (AsyncWorker[] lane : workers.values()) {
            for (AsyncWorker w : lane) {
                if (!w.isShuttingDown()) {
                    return false;
                }
            }
        }
        return true;
    }
}