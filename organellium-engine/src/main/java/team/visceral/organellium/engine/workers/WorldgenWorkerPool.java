package team.visceral.organellium.engine.workers;

import team.visceral.organellium.engine.scheduler.ChunkScheduler;
import team.visceral.organellium.engine.scheduler.ChunkTask;
import team.visceral.organellium.engine.scheduler.ChunkTaskKey;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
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
 */
// [DELTA] — Organellium Engine (F8): pool de workers worldgen.
public class WorldgenWorkerPool {

    /** Executes one phase of one chunk (bridge to MC worldgen). */
    public interface PhaseExecutor {
        /** Runs the phase; returns when complete. Throws on failure (task stays pending). */
        void execute(ChunkTask task) throws Exception;
    }

    private final ChunkScheduler scheduler;
    private final PhaseExecutor executor;
    private final ExecutorService pool;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger activeWorkers = new AtomicInteger(0);
    private final int workerCount;
    /** Tasks claimed by a worker but not yet completed — prevents double-execution. */
    private final Set<ChunkTaskKey> inFlight = new HashSet<>();

    public WorldgenWorkerPool(ChunkScheduler scheduler, PhaseExecutor executor, int workerCount) {
        this.scheduler = scheduler;
        this.executor = executor;
        this.workerCount = Math.max(1, workerCount);
        this.pool = Executors.newFixedThreadPool(this.workerCount, new ThreadFactory() {
            private final AtomicInteger n = new AtomicInteger();
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "organellium-worldgen-" + n.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        });
    }

    /** Starts the workers. Idempotent. */
    public synchronized void start() {
        if (running.getAndSet(true)) {
            return;
        }
        for (int i = 0; i < workerCount; i++) {
            pool.submit(this::workerLoop);
        }
    }

    /** Stops the workers gracefully (no new tasks; in-flight finish). */
    public synchronized void stop() {
        running.set(false);
        pool.shutdown();
    }

    /** Number of currently executing phases (for telemetry/status). */
    public int activeWorkers() {
        return activeWorkers.get();
    }

    /**
     * Exposes the underlying pool as a plain {@link Executor} — used by the
     * NeoForge bridge (F8, fase 2) to run vanilla worldgen phases off the server
     * thread WITHOUT engaging the drain loop ({@link #start()}). The drain loop
     * remains reserved for fase 3 (scheduler-driven worldgen).
     */
    public Executor executor() {
        return pool;
    }

    private void workerLoop() {
        while (running.get()) {
            List<ChunkTask> ready = scheduler.readyTasks();
            ChunkTask task = null;
            // Claim a task atomically: readyTasks + inFlight check + claim must be
            // under the same lock, or two workers double-execute the same phase.
            synchronized (scheduler) {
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
                // No work: wait for the next batch to avoid a busy spin.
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
                // Failed phase stays pending; the engine records telemetry elsewhere.
                synchronized (scheduler) {
                    inFlight.remove(claimedKey);
                }
            } finally {
                activeWorkers.decrementAndGet();
            }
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
        }, pool);
    }
}
