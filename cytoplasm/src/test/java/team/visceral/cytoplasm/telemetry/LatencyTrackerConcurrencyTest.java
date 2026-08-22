package team.visceral.cytoplasm.telemetry;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Regresión del crash 2026-08-22 (W2 threading): LatencyTracker era
 * not-thread-safe y los workers concurrentes del offloader corrompían el
 * LongArrayList interno (ArrayIndexOutOfBoundsException en add).
 */
class LatencyTrackerConcurrencyTest {

    @Test
    void concurrentAddNanosDoesNotCorrupt() throws Exception {
        LatencyTracker tracker = new LatencyTracker();
        int threads = 8;
        int addsPerThread = 20_000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        for (int t = 0; t < threads; t++) {
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < addsPerThread; i++) {
                        tracker.addNanos(0, 1_000); // 1µs fijo
                    }
                } catch (Throwable e) {
                    failure.compareAndSet(null, e);
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(30, TimeUnit.SECONDS), "timeout esperando workers");
        pool.shutdownNow();

        assertNull(failure.get(), "excepción en worker: " + failure.get());
        assertEquals(threads * addsPerThread, tracker.size(), "muestras perdidas por carrera");
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }
}
