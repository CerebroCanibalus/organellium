// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.bridge.cauce.scheduler;

import team.visceral.organellium.Organellium;
import team.visceral.organellium.render.bridge.cauce.CauceConfig;
import team.visceral.organellium.render.bridge.cauce.metrics.CauceLaneMetrics;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

// Encapsula un worker thread con su cola bloqueante, ejecuta CauceChunkJobRouter
// para cada tarea y reporta métricas al CauceLaneMetrics.
public final class CauceLaneExecutor {
    /**
     * Task priority within a lane. {@link #IMPORTANT} tasks (high-priority rebuilds,
     * player-facing chunks) are dequeued before {@link #NORMAL} tasks (background prefetch,
     * distant sorts).
     */
    public enum Priority {
        IMPORTANT(0),
        // [DELTA] (2026-10-28) Cauce-V C1: tercer nivel = anillo de distancia. El booleano
        // highPriority deja de ser la unica clave. (o_o)
        NEAR(1),
        NORMAL(2);

        final int order;

        Priority(int order) {
            this.order = order;
        }
    }

    private final CauceLane lane;
    private final ThreadPoolExecutor executor;
    private final ResizableSemaphore admissionSlots;

    private final AtomicLong submitted = new AtomicLong();
    private final AtomicLong completed = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong active = new AtomicLong();
    private final AtomicLong queued = new AtomicLong();
    private final AtomicLong importantQueued = new AtomicLong();

    private final AtomicInteger currentWorkers;
    private final AtomicInteger currentCapacity;

    private volatile boolean shutdown = false;

    public CauceLaneExecutor(CauceLane lane) {
        this.lane = lane;
        int initialCapacity = CauceConfig.capacityFor(lane);
        this.admissionSlots = new ResizableSemaphore(initialCapacity);
        this.currentCapacity = new AtomicInteger(initialCapacity);

        int workers = CauceConfig.workersFor(lane);
        this.currentWorkers = new AtomicInteger(workers);
        ThreadFactory threadFactory = new CauceThreadFactory(lane);
        // PriorityBlockingQueue so IMPORTANT tasks are dispatched before NORMAL ones.
        this.executor = new ThreadPoolExecutor(workers, workers, 0L, TimeUnit.MILLISECONDS,
                new PriorityBlockingQueue<>(), threadFactory, new ThreadPoolExecutor.AbortPolicy());
    }

    public CauceLane lane() {
        return this.lane;
    }

    public int workers() {
        return this.currentWorkers.get();
    }

    public int capacity() {
        return this.currentCapacity.get();
    }

    /**
     * W8 BACKPRESSURE REAL: retorna cuántos chunks están realmente en vuelo
     * (procesando ahora + esperando en la cola del ThreadPoolExecutor).
     * Esto refleja la saturación real del worker pool, no la admission permisiva.
     */
    public int inFlight() {
        return this.executor.getActiveCount() + this.executor.getQueue().size();
    }

    public void setWorkers(int workers) {
        if (this.shutdown) {
            return;
        }

        workers = Math.max(1, workers);

        // Keep admission capacity at least as large as the worker count so the
        // lane can always admit enough work to keep every worker busy.
        if (workers > this.currentCapacity.get()) {
            setCapacity(workers);
        }

        // ThreadPoolExecutor requires corePoolSize <= maximumPoolSize at all times.
        // Adjust the pair in the order that preserves the invariant.
        int currentCore = this.executor.getCorePoolSize();
        if (workers >= currentCore) {
            this.executor.setMaximumPoolSize(workers);
            this.executor.setCorePoolSize(workers);
        } else {
            this.executor.setCorePoolSize(workers);
            this.executor.setMaximumPoolSize(workers);
        }
        this.currentWorkers.set(workers);
    }

    public void setCapacity(int capacity) {
        if (this.shutdown) {
            return;
        }

        capacity = Math.max(1, capacity);
        this.admissionSlots.setMaxPermits(capacity);
        this.currentCapacity.set(capacity);
    }

    public void resize(int workers, int capacity) {
        if (capacity < workers) {
            capacity = workers;
        }
        setCapacity(capacity);
        setWorkers(workers);
    }

    public void submit(Runnable task) {
        submit(task, Priority.NORMAL);
    }

    public void submit(Runnable task, Priority priority) {
        if (this.shutdown) {
            throw new RejectedExecutionException("Lane " + this.lane + " is shut down");
        }

        if (!this.admissionSlots.tryAcquire()) {
            throw new RejectedExecutionException("Lane " + this.lane + " admission denied");
        }

        this.submitted.incrementAndGet();
        this.queued.incrementAndGet();
        if (priority == Priority.IMPORTANT) {
            this.importantQueued.incrementAndGet();
        }

        try {
            this.executor.execute(new PriorityTask(new MetricTask(task), priority));
        } catch (RejectedExecutionException e) {
            this.queued.decrementAndGet();
            this.submitted.decrementAndGet();
            this.rejected.incrementAndGet();
            this.admissionSlots.release();
            throw e;
        }
    }

    public <T> Future<T> submit(Callable<T> task) {
        return submit(task, Priority.NORMAL);
    }

    public <T> Future<T> submit(Callable<T> task, Priority priority) {
        if (this.shutdown) {
            throw new RejectedExecutionException("Lane " + this.lane + " is shut down");
        }

        if (!this.admissionSlots.tryAcquire()) {
            throw new RejectedExecutionException("Lane " + this.lane + " admission denied");
        }

        FutureTask<T> future = new FutureTask<>(new MetricCallable<>(task));
        this.submitted.incrementAndGet();
        this.queued.incrementAndGet();
        if (priority == Priority.IMPORTANT) {
            this.importantQueued.incrementAndGet();
        }

        try {
            this.executor.execute(new PriorityTask(future, priority));
        } catch (RejectedExecutionException e) {
            this.queued.decrementAndGet();
            this.submitted.decrementAndGet();
            this.rejected.incrementAndGet();
            this.admissionSlots.release();
            throw e;
        }

        return future;
    }

    public CauceLaneMetrics snapshot() {
        return new CauceLaneMetrics(
                this.submitted.get(),
                this.completed.get(),
                this.failed.get(),
                this.rejected.get(),
                this.active.get(),
                this.queued.get(),
                this.importantQueued.get()
        );
    }

    /**
     * Wraps a task with a priority so that {@link PriorityBlockingQueue} orders
     * {@link Priority#IMPORTANT} tasks ahead of {@link Priority#NORMAL} ones.
     * Among tasks of equal priority, FIFO order is preserved via a submission counter.
     */
    private static final class PriorityTask implements Runnable, Comparable<PriorityTask> {
        private static final AtomicLong SEQUENCE = new AtomicLong();

        private final Runnable delegate;
        private final int priorityOrder;
        private final long sequence;

        PriorityTask(Runnable delegate, Priority priority) {
            this.delegate = delegate;
            this.priorityOrder = priority.order;
            this.sequence = SEQUENCE.incrementAndGet();
        }

        @Override
        public void run() {
            this.delegate.run();
        }

        @Override
        public int compareTo(PriorityTask other) {
            int cmp = Integer.compare(this.priorityOrder, other.priorityOrder);
            if (cmp != 0) return cmp;
            return Long.compare(this.sequence, other.sequence);
        }
    }

    public void shutdown() {
        this.shutdown = true;
        this.executor.shutdown();
    }

    // [DELTA] (2026-10-28) Cauce-V C1: el que apaga el carril necesita saber cuando TERMINO para
    // soltar los builder de cada hilo (memoria off-heap). (u_u)
    public boolean awaitTermination(long timeout, TimeUnit unit) {
        try {
            return this.executor.awaitTermination(timeout, unit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public boolean isShutdown() {
        return this.shutdown;
    }

    private final class MetricTask implements Runnable {
        private final Runnable delegate;

        MetricTask(Runnable delegate) {
            this.delegate = delegate;
        }

        @Override
        public void run() {
            CauceLaneExecutor.this.queued.decrementAndGet();
            CauceLaneExecutor.this.active.incrementAndGet();

            try {
                this.delegate.run();
                CauceLaneExecutor.this.completed.incrementAndGet();
            } catch (Throwable t) {
                CauceLaneExecutor.this.failed.incrementAndGet();
                Organellium.logger().error("Task failed on lane {}", CauceLaneExecutor.this.lane, t);
                throw t;
            } finally {
                CauceLaneExecutor.this.active.decrementAndGet();
                CauceLaneExecutor.this.admissionSlots.release();
            }
        }
    }

    private final class MetricCallable<T> implements Callable<T> {
        private final Callable<T> delegate;

        MetricCallable(Callable<T> delegate) {
            this.delegate = delegate;
        }

        @Override
        public T call() throws Exception {
            CauceLaneExecutor.this.queued.decrementAndGet();
            CauceLaneExecutor.this.active.incrementAndGet();

            try {
                T result = this.delegate.call();
                CauceLaneExecutor.this.completed.incrementAndGet();
                return result;
            } catch (Exception e) {
                CauceLaneExecutor.this.failed.incrementAndGet();
                Organellium.logger().error("Task failed on lane {}", CauceLaneExecutor.this.lane, e);
                throw e;
            } finally {
                CauceLaneExecutor.this.active.decrementAndGet();
                CauceLaneExecutor.this.admissionSlots.release();
            }
        }
    }

    private static final class CauceThreadFactory implements ThreadFactory {
        private final CauceLane lane;
        private final AtomicLong counter = new AtomicLong();

        CauceThreadFactory(CauceLane lane) {
            this.lane = lane;
        }

        @Override
        public Thread newThread(Runnable r) {
            Thread thread = new Thread(r, "cauce-" + this.lane.name().toLowerCase() + "-" + this.counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }

    /**
     * Semaphore that supports changing the maximum number of permits at runtime.
     * Already-acquired permits are never revoked; the new limit only affects future
     * {@link #tryAcquire()} calls. This is intentional best-effort backpressure.
     */
    private static final class ResizableSemaphore {
        private final Semaphore semaphore;
        private final AtomicInteger maxPermits;

        ResizableSemaphore(int initialPermits) {
            this.maxPermits = new AtomicInteger(initialPermits);
            this.semaphore = new Semaphore(initialPermits);
        }

        int maxPermits() {
            return this.maxPermits.get();
        }

        synchronized void setMaxPermits(int newMax) {
            newMax = Math.max(1, newMax);
            int currentMax = this.maxPermits.get();
            int delta = newMax - currentMax;

            if (delta == 0) {
                return;
            }

            this.maxPermits.set(newMax);

            if (delta > 0) {
                this.semaphore.release(delta);
            } else {
                int available = this.semaphore.drainPermits();
                int newAvailable = Math.max(0, available + delta);
                this.semaphore.release(newAvailable);
            }
        }

        boolean tryAcquire() {
            return this.semaphore.tryAcquire();
        }

        void release() {
            this.semaphore.release();
        }
    }
}
