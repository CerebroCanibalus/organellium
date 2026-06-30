package team.visceral.organellium.impl.cauce.scheduler;

import team.visceral.organellium.impl.Organellium;
import team.visceral.organellium.impl.cauce.CauceConfig;
import team.visceral.organellium.impl.cauce.metrics.CauceLaneMetrics;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

public final class CauceLaneExecutor {
    private final CauceLane lane;
    private final ExecutorService executor;
    private final Semaphore admissionSlots;

    private final AtomicLong submitted = new AtomicLong();
    private final AtomicLong completed = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong active = new AtomicLong();
    private final AtomicLong queued = new AtomicLong();

    private volatile boolean shutdown = false;

    public CauceLaneExecutor(CauceLane lane) {
        this.lane = lane;
        this.admissionSlots = new Semaphore(CauceConfig.capacityFor(lane));

        int workers = CauceConfig.workersFor(lane);
        ThreadFactory threadFactory = new CauceThreadFactory(lane);
        this.executor = new ThreadPoolExecutor(workers, workers, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), threadFactory, new ThreadPoolExecutor.AbortPolicy());
    }

    public CauceLane lane() {
        return this.lane;
    }

    public void submit(Runnable task) {
        if (this.shutdown) {
            throw new RejectedExecutionException("Lane " + this.lane + " is shut down");
        }

        if (!this.admissionSlots.tryAcquire()) {
            throw new RejectedExecutionException("Lane " + this.lane + " admission denied");
        }

        this.submitted.incrementAndGet();
        this.queued.incrementAndGet();

        try {
            this.executor.execute(new MetricTask(task));
        } catch (RejectedExecutionException e) {
            this.queued.decrementAndGet();
            this.submitted.decrementAndGet();
            this.admissionSlots.release();
            throw e;
        }
    }

    public <T> Future<T> submit(Callable<T> task) {
        if (this.shutdown) {
            throw new RejectedExecutionException("Lane " + this.lane + " is shut down");
        }

        if (!this.admissionSlots.tryAcquire()) {
            throw new RejectedExecutionException("Lane " + this.lane + " admission denied");
        }

        FutureTask<T> future = new FutureTask<>(new MetricCallable<>(task));
        this.submitted.incrementAndGet();
        this.queued.incrementAndGet();

        try {
            this.executor.execute(future);
        } catch (RejectedExecutionException e) {
            this.queued.decrementAndGet();
            this.submitted.decrementAndGet();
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
                this.active.get(),
                this.queued.get()
        );
    }

    public void shutdown() {
        this.shutdown = true;
        this.executor.shutdown();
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
}
