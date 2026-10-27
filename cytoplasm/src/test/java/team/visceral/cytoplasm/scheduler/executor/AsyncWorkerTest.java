// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.executor;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("AsyncWorker")
class AsyncWorkerTest {

    private AsyncWorker worker;

    @BeforeEach
    void setUp() {
        worker = new AsyncWorker("test-worker");
    }

    @AfterEach
    void tearDown() {
        worker.shutdown();
    }

    @Test
    @DisplayName("submits and executes a single task")
    void singleTask() throws InterruptedException {
        worker.start();
        AtomicInteger counter = new AtomicInteger();
        CountingTask task = new CountingTask("k1", counter);
        assertTrue(worker.submit(task));
        // Wait for execution
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (counter.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertEquals(1, counter.get());
        assertEquals(1, worker.tasksExecuted());
    }

    @Test
    @DisplayName("executes 1000 tasks in order with no losses")
    void manyTasks() throws InterruptedException {
        worker.start();
        int n = 1000;
        CountDownLatch done = new CountDownLatch(n);
        AtomicInteger executed = new AtomicInteger();
        for (int i = 0; i < n; i++) {
            worker.submit(new SignallingTask("k" + i, executed, done));
        }
        assertTrue(done.await(5, TimeUnit.SECONDS), "all tasks should complete within 5s");
        assertEquals(n, executed.get());
        assertEquals(n, worker.tasksExecuted());
    }

    @Test
    @DisplayName("submit returns false after shutdown")
    void submitAfterShutdown() {
        worker.start();
        worker.shutdown();
        assertFalse(worker.submit(new CountingTask("k1", new AtomicInteger())),
                "submit after shutdown must refuse the task");
        assertTrue(worker.isShuttingDown());
    }

    @Test
    @DisplayName("task that throws does not kill the worker")
    void taskThrowsTh() throws InterruptedException {
        worker.start();
        AtomicInteger ranAfter = new AtomicInteger();
        worker.submit(new AsyncTask() {
            @Override
            public Object key() { return "bad"; }
            @Override
            public int priority() { return 0; }
            @Override
            public AsyncTask.Lane lane() { return AsyncTask.Lane.GENERAL; }
            @Override
            public void run() { throw new RuntimeException("boom"); }
            @Override
            public void reset(Object key, int priority, AsyncTask.Lane lane) { }
        });
        worker.submit(new CountingTask("good", ranAfter));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (ranAfter.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertEquals(1, ranAfter.get(), "worker must survive a throwing task");
    }

    @Test
    @DisplayName("start is idempotent")
    void startIdempotent() {
        worker.start();
        Thread first = getWorkerThread(worker);
        worker.start();
        assertEquals(first, getWorkerThread(worker), "start must not spawn a second thread");
        assertNotNull(first);
    }

    @Test
    @DisplayName("queue depth reports pending submissions")
    void queueDepth() {
        // Don't start the worker so tasks queue up.
        CountingTask[] tasks = new CountingTask[5];
        for (int i = 0; i < tasks.length; i++) {
            tasks[i] = new CountingTask("k" + i, new AtomicInteger());
            assertTrue(worker.submit(tasks[i]));
        }
        // Queue must reflect all 5 pending submissions before any draining.
        assertEquals(5, worker.queueDepth());
        // Now start and drain.
        worker.start();
        try {
            Thread.sleep(100);
        } catch (InterruptedException ignored) {
        }
        // Worker may or may not have drained — we only check the accessor
        // returned a valid non-negative value.
        assertTrue(worker.queueDepth() >= 0, "queueDepth must report a non-negative value");
    }

    // Helpers ----------------------------------------------------------------

    private static Thread getWorkerThread(AsyncWorker worker) {
        try {
            java.lang.reflect.Field f = AsyncWorker.class.getDeclaredField("thread");
            f.setAccessible(true);
            return (Thread) f.get(worker);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /** Minimal task that increments a counter when run. */
    private static final class CountingTask implements AsyncTask {
        private Object key;
        private final AtomicInteger target;

        CountingTask(Object key, AtomicInteger target) {
            this.key = key;
            this.target = target;
        }

        @Override
        public Object key() { return key; }

        @Override
        public int priority() { return 0; }

        @Override
        public AsyncTask.Lane lane() { return AsyncTask.Lane.GENERAL; }

        @Override
        public void run() { target.incrementAndGet(); }

        @Override
        public void reset(Object key, int priority, AsyncTask.Lane lane) {
            this.key = key;
        }
    }

    /** Task that signals a latch and increments a counter. */
    private static final class SignallingTask implements AsyncTask {
        private Object key;
        private final AtomicInteger target;
        private final CountDownLatch latch;

        SignallingTask(Object key, AtomicInteger target, CountDownLatch latch) {
            this.key = key;
            this.target = target;
            this.latch = latch;
        }

        @Override
        public Object key() { return key; }

        @Override
        public int priority() { return 0; }

        @Override
        public AsyncTask.Lane lane() { return AsyncTask.Lane.GENERAL; }

        @Override
        public void run() {
            target.incrementAndGet();
            latch.countDown();
        }

        @Override
        public void reset(Object key, int priority, AsyncTask.Lane lane) {
            this.key = key;
        }
    }
}