// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.concurrent;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for FASE 2.0 — ConcurrentFlagMatrix (thread-safe multi-bit flag set).
 *
 * <p>Pure JUnit (no Minecraft). Verifies:
 * <ul>
 *   <li>Single-threaded get/set/clear semantics</li>
 *   <li>Bit packing correctness (flags independent)</li>
 *   <li>compareAndSetFlag CAS semantics (success + failure cases)</li>
 *   <li>Multi-threaded setFlag never loses updates (no lost writes)</li>
 *   <li>CAS contention telemetry records failures correctly</li>
 *   <li>snapshot() returns atomic view of all bits</li>
 *   <li>Index validation throws on out-of-range</li>
 *   <li>anyFlagSet / allFlagsSet / clearAllFlags</li>
 * </ul>
 */
class ConcurrentFlagMatrixTest {

    private ConcurrentFlagMatrix matrix;

    @BeforeEach
    void setUp() {
        this.matrix = new ConcurrentFlagMatrix("test");
        this.matrix.resetCounters();
    }

    @Test
    void rejectsNullOrEmptyName() {
        assertThrows(IllegalArgumentException.class,
                () -> new ConcurrentFlagMatrix(null));
        assertThrows(IllegalArgumentException.class,
                () -> new ConcurrentFlagMatrix(""));
    }

    @Test
    void rejectsInvalidMaxFlags() {
        assertThrows(IllegalArgumentException.class,
                () -> new ConcurrentFlagMatrix("x", 0));
        assertThrows(IllegalArgumentException.class,
                () -> new ConcurrentFlagMatrix("x", 33));
        // boundary: 1 and 32 are valid
        assertDoesNotThrow(() -> new ConcurrentFlagMatrix("x", 1));
        assertDoesNotThrow(() -> new ConcurrentFlagMatrix("x", 32));
    }

    @Test
    void allFlagsStartCleared() {
        for (int i = 0; i < 32; i++) {
            assertFalse(matrix.getFlag(i), "flag " + i + " must start cleared");
        }
        assertFalse(matrix.anyFlagSet());
    }

    @Test
    void setFlagSetsBit() {
        assertTrue(matrix.setFlag(3));
        assertTrue(matrix.getFlag(3));
        assertFalse(matrix.getFlag(2));
        assertFalse(matrix.getFlag(4));
        assertTrue(matrix.anyFlagSet());
        assertEquals(1L, matrix.writeCount());
    }

    @Test
    void clearFlagClearsBit() {
        matrix.setFlag(5);
        assertFalse(matrix.clearFlag(5));
        assertFalse(matrix.getFlag(5));
        assertEquals(2L, matrix.writeCount());
    }

    @Test
    void flagsAreIndependent() {
        matrix.setFlag(0);
        matrix.setFlag(15);
        matrix.setFlag(31);
        assertTrue(matrix.getFlag(0));
        assertTrue(matrix.getFlag(15));
        assertTrue(matrix.getFlag(31));
        assertFalse(matrix.getFlag(1));
        assertFalse(matrix.getFlag(14));
        assertFalse(matrix.getFlag(16));
        assertFalse(matrix.getFlag(30));
        matrix.clearFlag(15);
        assertTrue(matrix.getFlag(0));
        assertFalse(matrix.getFlag(15));
        assertTrue(matrix.getFlag(31));
    }

    @Test
    void compareAndSetSuccess() {
        matrix.setFlag(7);
        // flag 7 is currently true; CAS true->false should succeed
        assertTrue(matrix.compareAndSetFlag(7, true, false));
        assertFalse(matrix.getFlag(7));
        // flag 7 is now false; CAS false->true should succeed
        assertTrue(matrix.compareAndSetFlag(7, false, true));
        assertTrue(matrix.getFlag(7));
    }

    @Test
    void compareAndSetFailure() {
        matrix.setFlag(7);
        // flag 7 is currently true; CAS false->true should fail
        assertFalse(matrix.compareAndSetFlag(7, false, true));
        assertTrue(matrix.getFlag(7), "flag must remain unchanged after CAS failure");
        assertEquals(1L, matrix.casAttemptCount());
        assertEquals(1L, matrix.casFailureCount());
    }

    @Test
    void multiThreadedSetFlagNeverLosesUpdates() throws Exception {
        int threads = 16;
        int setsPerThread = 1000;
        // Each thread sets a different flag (0..threads-1)
        ExecutorService exec = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int flag = t;
            exec.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < setsPerThread; i++) {
                        matrix.setFlag(flag);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS));
        exec.shutdown();
        for (int t = 0; t < threads; t++) {
            assertTrue(matrix.getFlag(t), "flag " + t + " must remain set");
        }
        assertEquals((long) threads * setsPerThread, matrix.writeCount());
    }

    @Test
    void multiThreadedCompareAndSetContention() throws Exception {
        // Hammer flag 0 with concurrent CAS attempts to verify telemetry
        matrix.setFlag(0);
        int threads = 8;
        int perThread = 500;
        ExecutorService exec = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger successes = new AtomicInteger();
        for (int t = 0; t < threads; t++) {
            exec.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        // Half the threads expect true->false, half expect false->true
                        boolean expect = (i % 2 == 0);
                        if (matrix.compareAndSetFlag(0, expect, !expect)) {
                            successes.incrementAndGet();
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS));
        exec.shutdown();
        // successes + failures must equal total attempts
        assertEquals((long) threads * perThread,
                successes.get() + matrix.casFailureCount());
        assertEquals((long) threads * perThread, matrix.casAttemptCount());
    }

    @Test
    void snapshotIsAtomic() {
        matrix.setFlag(1);
        matrix.setFlag(3);
        matrix.setFlag(31);
        int snap = matrix.snapshot();
        assertEquals((1 << 1) | (1 << 3) | (1 << 31), snap);
    }

    @Test
    void anyAndAllFlagPredicates() {
        assertFalse(matrix.anyFlagSet());
        matrix.setFlag(0);
        assertTrue(matrix.anyFlagSet());
        // With custom maxFlags, allFlagsSet checks [0, maxFlags)
        ConcurrentFlagMatrix small = new ConcurrentFlagMatrix("small", 4);
        small.setFlag(0);
        small.setFlag(1);
        small.setFlag(2);
        small.setFlag(3);
        assertTrue(small.allFlagsSet());
        small.clearFlag(2);
        assertFalse(small.allFlagsSet());
        assertTrue(small.anyFlagSet());
    }

    @Test
    void clearAllFlagsResets() {
        matrix.setFlag(0);
        matrix.setFlag(10);
        matrix.setFlag(31);
        assertTrue(matrix.anyFlagSet());
        matrix.clearAllFlags();
        assertFalse(matrix.anyFlagSet());
        for (int i = 0; i < 32; i++) {
            assertFalse(matrix.getFlag(i));
        }
    }

    @Test
    void indexOutOfRangeThrows() {
        assertThrows(IndexOutOfBoundsException.class, () -> matrix.setFlag(-1));
        assertThrows(IndexOutOfBoundsException.class, () -> matrix.setFlag(32));
        assertThrows(IndexOutOfBoundsException.class, () -> matrix.getFlag(99));
        assertThrows(IndexOutOfBoundsException.class,
                () -> matrix.compareAndSetFlag(32, false, true));
    }

    @Test
    void casFailureRatioCalculation() {
        assertEquals(0.0, matrix.casFailureRatio(), "no attempts = 0 ratio");
        // Force failures: set flag, then CAS expecting clear -> mismatch.
        matrix.setFlag(0);
        matrix.compareAndSetFlag(0, false, true);  // fail: flag is true, expected false
        matrix.setFlag(1);
        matrix.compareAndSetFlag(1, false, true);  // fail: flag is true, expected false
        assertEquals(1.0, matrix.casFailureRatio(),
                "2/2 attempts failed = 1.0 ratio");
        // Force a success: clear flag, CAS expecting clear -> match.
        matrix.clearFlag(0);
        matrix.compareAndSetFlag(0, false, true);  // success: flag is false, expected false
        // Total: 3 attempts, 2 failures = 0.6667
        assertEquals(2.0 / 3.0, matrix.casFailureRatio(), 0.01,
                "2 fails of 3 attempts = 0.667");
    }

    @Test
    void resetCountersOnlyAffectsTelemetry() {
        matrix.setFlag(5);
        matrix.compareAndSetFlag(0, false, true);
        assertTrue(matrix.writeCount() > 0);
        assertTrue(matrix.casAttemptCount() > 0);
        matrix.resetCounters();
        assertEquals(0L, matrix.writeCount());
        assertEquals(0L, matrix.casAttemptCount());
        // Flags NOT cleared
        assertTrue(matrix.getFlag(5));
    }

    @Test
    void reportContainsKeyCounters() {
        matrix.setFlag(0);
        matrix.setFlag(1);
        matrix.compareAndSetFlag(0, false, true);
        String r = matrix.report();
        assertTrue(r.startsWith("ConcurrentFlagMatrix[name=test"));
        assertTrue(r.contains("writes="));
        assertTrue(r.contains("cas_attempts="));
        assertTrue(r.contains("cas_failures="));
    }
}