// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.executor;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

/**
 * A single-threaded worker that drains an {@link AsyncTask} queue.
 *
 * <p>One worker, one lane, one queue. Workers are isolated: a slow GPU
 * task never stalls a BUILD worker. Lanes share nothing except the JVM
 * scheduler.</p>
 *
 * <p>Parking strategy:</p>
 * <ul>
 *   <li>Idle worker calls {@link LockSupport#parkNanos(Object, long)} for
 *       a short timeout (default 1ms). Cheap when uncontended.</li>
 *   <li>Submission calls {@link LockSupport#unpark(Thread)} so the worker
 *       wakes immediately on first task.</li>
 *   <li>{@link #shutdown()} unparks with a sentinel and the worker exits
 *       cleanly on the next loop iteration.</li>
 * </ul>
 *
 * <p>Exception handling: a task that throws is logged to {@code System.err}
 * and the worker continues. This matches the FASE 1.A
 * {@code BusyRefCounter} listener policy — exceptions must never kill a
 * worker.</p>
 */
public class AsyncWorker implements Runnable {

    private static final long PARK_TIMEOUT_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    private final String name;
    private final LinkedBlockingQueue<AsyncTask> queue;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private Thread thread;

    /** Number of tasks executed by this worker since startup. */
    private long tasksExecuted;

    public AsyncWorker(String name) {
        this.name = name;
        this.queue = new LinkedBlockingQueue<>();
    }

    /** Starts the worker thread. Idempotent — second call is a no-op. */
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        Thread t = new Thread(this, name);
        t.setDaemon(true);
        this.thread = t;
        t.start();
    }

    /**
     * Submits a task to this worker's queue. Returns false if the worker
     * is shutting down (task is NOT enqueued). Tasks may be submitted
     * before {@link #start()} — they queue until the worker drains them.
     */
    public boolean submit(AsyncTask task) {
        if (shuttingDown.get()) {
            return false;
        }
        boolean added = queue.offer(task);
        if (added) {
            // Wake the worker if it was parked.
            Thread t = this.thread;
            if (t != null) {
                LockSupport.unpark(t);
            }
        }
        return added;
    }

    /** Approximate queue depth. */
    public int queueDepth() {
        return queue.size();
    }

    /** Number of tasks executed since startup. */
    public long tasksExecuted() {
        return tasksExecuted;
    }

    /**
     * Signals the worker to exit at the next iteration. Drains the queue
     * first so in-flight tasks still run. Returns immediately; the thread
     * exits asynchronously.
     */
    public void shutdown() {
        shuttingDown.set(true);
        Thread t = this.thread;
        if (t != null) {
            LockSupport.unpark(t);
        }
    }

    /** True after {@link #shutdown()} has been called. */
    public boolean isShuttingDown() {
        return shuttingDown.get();
    }

    @Override
    public void run() {
        while (running.get()) {
            AsyncTask task = null;
            try {
                // Drain any immediate work first (don't park if we have a backlog).
                task = queue.poll();
                while (task != null) {
                    execute(task);
                    if (shuttingDown.get() && queue.isEmpty()) {
                        return;
                    }
                    task = queue.poll();
                }
                // No immediate work — park briefly and re-check.
                LockSupport.parkNanos(PARK_TIMEOUT_NANOS);
                if (Thread.interrupted()) {
                    // Honour interrupt only on shutdown (no per-task interrupts).
                    if (shuttingDown.get()) {
                        return;
                    }
                }
            } catch (Throwable t) {
                // Worker must survive any unexpected error.
                System.err.println("[AsyncWorker " + name + "] loop error: " + t);
            }
        }
    }

    private void execute(AsyncTask task) {
        try {
            task.run();
        } catch (Throwable t) {
            System.err.println("[AsyncWorker " + name + "] task threw: " + t);
        } finally {
            tasksExecuted++;
        }
    }
}