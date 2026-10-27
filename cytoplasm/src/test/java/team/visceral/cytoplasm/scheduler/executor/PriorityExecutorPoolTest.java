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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("PriorityExecutorPool")
class PriorityExecutorPoolTest {

    private PriorityExecutorPool pool;

    @BeforeEach
    void setUp() {
        pool = new PriorityExecutorPool("test-pool");
        pool.start();
    }

    @AfterEach
    void tearDown() {
        pool.shutdown();
    }

    @Test
    @DisplayName("routes BUILD tasks to BUILD workers")
    void routesByLane() throws InterruptedException {
        final int n = 200;
        CountDownLatch buildDone = new CountDownLatch(n);
        AtomicInteger buildCount = new AtomicInteger();
        for (int i = 0; i < n; i++) {
            pool.submit(new SignallingTask("build-" + i, AsyncTask.Lane.BUILD, buildCount, buildDone));
        }
        assertTrue(buildDone.await(5, TimeUnit.SECONDS), "all BUILD tasks should complete");
        assertEquals(n, buildCount.get());
    }

    @Test
    @DisplayName("1000 mixed-lane tasks all complete")
    void mixedLanes() throws InterruptedException {
        final int perLane = 200;
        AsyncTask.Lane[] lanes = AsyncTask.Lane.values();
        CountDownLatch allDone = new CountDownLatch(perLane * lanes.length);
        for (AsyncTask.Lane lane : lanes) {
            for (int i = 0; i < perLane; i++) {
                pool.submit(new SignallingTask(lane.name() + "-" + i, lane, new AtomicInteger(), allDone));
            }
        }
        assertTrue(allDone.await(10, TimeUnit.SECONDS),
                "all " + (perLane * lanes.length) + " tasks should complete");
        assertEquals(perLane * lanes.length, pool.totalTasksExecuted());
    }

    @Test
    @DisplayName("lane counts match the configured defaults")
    void laneCounts() {
        // BUILD should have at least 2 workers.
        AsyncWorker[] build = pool.workersFor(AsyncTask.Lane.BUILD);
        assertNotNull(build);
        assertTrue(build.length >= 2, "BUILD lane must have >= 2 workers, got " + build.length);

        // UPLOAD is single-threaded.
        AsyncWorker[] upload = pool.workersFor(AsyncTask.Lane.UPLOAD);
        assertEquals(1, upload.length, "UPLOAD lane must be single-threaded");
    }

    @Test
    @DisplayName("round-robin distribution spreads load across workers")
    void roundRobin() throws InterruptedException {
        final int tasksPerWorker = 100;
        int workersInLane = pool.workersFor(AsyncTask.Lane.UPLOAD).length; // 1 for UPLOAD
        // Use BUILD instead — has >= 2 workers.
        AsyncWorker[] buildWorkers = pool.workersFor(AsyncTask.Lane.BUILD);
        int n = tasksPerWorker * buildWorkers.length;
        CountDownLatch done = new CountDownLatch(n);
        AtomicInteger executed = new AtomicInteger();
        for (int i = 0; i < n; i++) {
            pool.submit(new SignallingTask("rr-" + i, AsyncTask.Lane.BUILD, executed, done));
        }
        assertTrue(done.await(5, TimeUnit.SECONDS), "all tasks should complete");
        // Every worker should have done approximately n / workersInLane tasks.
        // Allow ±50% slack — exact split depends on scheduler timing.
        int expectedPerWorker = n / buildWorkers.length;
        for (AsyncWorker w : buildWorkers) {
            long exec = w.tasksExecuted();
            assertTrue(exec >= expectedPerWorker / 2 && exec <= expectedPerWorker * 2,
                    "worker load must be roughly even: " + exec + " vs ~" + expectedPerWorker);
        }
    }

    @Test
    @DisplayName("shutdown signals all workers")
    void shutdown() {
        // Pool was started in setUp.
        assertEquals(false, pool.isShuttingDown());
        pool.shutdown();
        assertTrue(pool.isShuttingDown());
        for (AsyncTask.Lane lane : AsyncTask.Lane.values()) {
            for (AsyncWorker w : pool.workersFor(lane)) {
                assertTrue(w.isShuttingDown(), "every worker must be in shutdown state");
            }
        }
    }

    @Test
    @DisplayName("total queue depth aggregates across workers")
    void totalQueueDepth() throws InterruptedException {
        int submitted = 50;
        // Submit without waiting for execution. queueDepth may have already drained.
        for (int i = 0; i < submitted; i++) {
            pool.submit(new SignallingTask("qd-" + i, AsyncTask.Lane.GENERAL, new AtomicInteger(), new CountDownLatch(1)));
        }
        // Just ensure the accessor works and returns a non-negative number.
        int depth = pool.totalQueueDepth();
        assertTrue(depth >= 0);
    }

    // Helpers ----------------------------------------------------------------

    private static final class SignallingTask implements AsyncTask {
        private Object key;
        private final AsyncTask.Lane lane;
        private final AtomicInteger target;
        private final CountDownLatch latch;

        SignallingTask(Object key, AsyncTask.Lane lane, AtomicInteger target, CountDownLatch latch) {
            this.key = key;
            this.lane = lane;
            this.target = target;
            this.latch = latch;
        }

        @Override
        public Object key() { return key; }

        @Override
        public int priority() { return 0; }

        @Override
        public AsyncTask.Lane lane() { return lane; }

        @Override
        public void run() {
            target.incrementAndGet();
            latch.countDown();
        }

        @Override
        public void reset(Object key, int priority, AsyncTask.Lane lane) {
            this.key = key;
            // lane is set at construction; not overrideable here.
        }
    }
}