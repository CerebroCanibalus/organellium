// [DELTA] Organellium (2026-08-28) - Module: engine
package team.visceral.organellium.engine.workers;

import team.visceral.cytoplasm.scheduler.executor.AsyncTask;
import team.visceral.cytoplasm.scheduler.executor.PriorityExecutorPool;
import team.visceral.organellium.engine.scheduler.ChunkScheduler;
import team.visceral.organellium.engine.scheduler.ChunkTask;
import team.visceral.organellium.engine.scheduler.ChunkTaskKey;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Worldgen worker pool (Engine F8, capa 2): drains {@link ChunkScheduler#readyTasks()}
 * across N parallel workers.
 *
 * <p>The pool only decides <em>what</em> runs and <em>when</em>; the actual phase
 * execution is delegated to a {@link PhaseExecutor} supplied by the caller (the
 * NeoForge bridge), which maps phase names onto real Minecraft {@code ChunkStatus}
 * work. This keeps the engine free of Minecraft/GL dependencies (testable).</p>
 *
 * <p>Anti-starvation (ENGINE.md 3.1): the scheduler's ready list is already priority-
 * sorted; workers always take the first available task, so near chunks are served
 * first. Backpressure is implicit — tasks are only completed via
 * {@link #complete(ChunkTask)} after the executor finishes.</p>
 *
 * <p>FASE 1.F.1: the underlying pool is now Cytoplasm's
 * {@link PriorityExecutorPool} (lane-aware) instead of a plain
 * {@code Executors.newFixedThreadPool}. The drain loop runs on the BUILD
 * lane; future work routes other phases to IO / UPLOAD / GPU lanes
 * (FASE 1.F.5).</p>
 */
public class WorldgenWorkerPool {

    /** Executes one phase of one chunk (bridge to MC worldgen). */
    public interface PhaseExecutor {
        /** Runs the phase; returns when complete. Throws on failure (task stays pending). */
        void execute(ChunkTask task) throws Exception;
    }

    private final ChunkScheduler scheduler;
    private final PhaseExecutor executor;
    private final PriorityExecutorPool executorPool;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger activeWorkers = new AtomicInteger(0);
    private final int workerCount;
    /** Tasks claimed by a worker but not yet completed — prevents double-execution. */
    private final Set<ChunkTaskKey> inFlight = new HashSet<>();

    public WorldgenWorkerPool(ChunkScheduler scheduler, PhaseExecutor executor, int workerCount) {
        this.scheduler = scheduler;
        this.executor = executor;
        this.workerCount = Math.max(1, workerCount);
        // FASE 1.F.1: lane-aware pool instead of plain ExecutorService.
        // FASE 2.0: markWorldgen() opts all lanes into the Cytoplasm thread-safety
        // whitelist so vanilla random access from drain-loop workers is not
        // flagged when thread-check is enabled.
        // Naming convention matches the engine's other pools.
        this.executorPool = new PriorityExecutorPool("organellium-worldgen").markWorldgen();
    }

    /** Starts the workers. Idempotent. */
    public synchronized void start() {
        if (running.getAndSet(true)) {
            return;
        }
        executorPool.start();
        // Submit one long-running drain task per worker. Each task runs on the
        // BUILD lane and parks between polls via LockSupport (handled by the
        // underlying PriorityExecutorPool worker thread).
        for (int i = 0; i < workerCount; i++) {
            executorPool.submit(new DrainLoopTask("worldgen-" + i));
        }
    }

    /** Stops the workers gracefully (no new tasks; in-flight finish). */
    public synchronized void stop() {
        running.set(false);
        executorPool.shutdown();
    }

    /** Number of currently executing phases (for telemetry/status). */
    public int activeWorkers() {
        return activeWorkers.get();
    }

    /** Approximate queue depth across all lanes (for telemetry). */
    public int queueDepth() {
        return executorPool.totalQueueDepth();
    }

    /**
     * Exposes the underlying pool as a plain {@link Executor} — used by the
     * NeoForge bridge (F8, fase 2) to run vanilla worldgen phases off the server
     * thread WITHOUT engaging the drain loop ({@link #start()}). The drain loop
     * remains reserved for fase 3 (scheduler-driven worldgen).
     *
     * <p>FASE 1.F.1: returns a delegating Executor that wraps each Runnable
     * as a one-shot BUILD-lane {@link AsyncTask}. The bridge's call sites
     * stay unchanged.</p>
     */
    public Executor executor() {
        // Auto-start the lane-aware pool on first use so callers don't have to
        // explicitly invoke start() before submitting ad-hoc tasks via this
        // executor. This preserves the F8-era API where newFixedThreadPool
        // would auto-start on first submit. The drain loop (also started in
        // start()) is independent — submitting here does NOT begin draining
        // the scheduler; it only ensures lane workers are running so this
        // one-shot task is picked up.
        start();
        return command -> {
            AsyncTask oneShot = new AsyncTask() {
                @Override public Object key() { return "worldgen-oneshot"; }
                @Override public int priority() { return 0; }
                @Override public AsyncTask.Lane lane() { return AsyncTask.Lane.BUILD; }
                @Override public void run() throws Exception { command.run(); }
                @Override public void reset(Object key, int priority, AsyncTask.Lane lane) {
                    throw new UnsupportedOperationException("one-shot task is not pooled");
                }
            };
            executorPool.submit(oneShot);
        };
    }

    /** Long-running drain task submitted once per worker. */
    private final class DrainLoopTask implements AsyncTask {
        private final String name;
        DrainLoopTask(String name) {
            this.name = name;
        }

        @Override public Object key() { return name; }
        @Override public int priority() { return Integer.MIN_VALUE; } // drain is background
        @Override public AsyncTask.Lane lane() { return AsyncTask.Lane.BUILD; }

        @Override
        public void run() {
            // Drain loop is invoked once per worker submission; it runs
            // until stop() flips running to false.
            while (running.get()) {
                ChunkTask task = null;
                synchronized (scheduler) {
                    List<ChunkTask> ready = scheduler.readyTasks();
                    for (ChunkTask candidate : ready) {
                        ChunkTaskKey key = ChunkTaskKey.of(candidate.position(), candidate.phase());
                        if (!scheduler.isPhaseDone(candidate.position(), candidate.phase())
                                && !inFlight.contains(key)) {
                            task = candidate;
                            inFlight.add(key);
                            break;
                        }
                    }
                }
                if (task == null) {
                    sleepQuietly(2);
                    continue;
                }
                ChunkTaskKey claimedKey = ChunkTaskKey.of(task.position(), task.phase());
                activeWorkers.incrementAndGet();
                try {
                    executor.execute(task);
                    synchronized (scheduler) {
                        scheduler.markPhaseDone(task.position(), task.phase());
                        inFlight.remove(claimedKey);
                    }
                } catch (Exception e) {
                    synchronized (scheduler) {
                        inFlight.remove(claimedKey);
                    }
                } finally {
                    activeWorkers.decrementAndGet();
                }
            }
        }

        @Override
        public void reset(Object key, int priority, AsyncTask.Lane lane) {
            throw new UnsupportedOperationException("DrainLoopTask is not pooled");
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // Convenience for the NeoForge bridge: submit one phase and wait (used by tests).
    public CompletableFuture<Void> submitAndWait(ChunkTask task) {
        return CompletableFuture.runAsync(() -> {
            try {
                executor.execute(task);
                scheduler.markPhaseDone(task.position(), task.phase());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, executor());
    }
}
