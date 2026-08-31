// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.engine.bridge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for FASE 2.1 — ChunkSystem bridge interface + DefaultChunkSystem.
 *
 * <p>Pure JUnit (no Minecraft). Verifies:
 * <ul>
 *   <li>Default implementation is observation-only by default</li>
 *   <li>orderChunks returns the input set in iteration order (no reorder)</li>
 *   <li>orderChunks respects maxBatch soft cap</li>
 *   <li>Hooks (onBeforeSchedule, onChunkComplete) record telemetry</li>
 *   <li>Telemetry counters are atomic and thread-safe</li>
 *   <li>ChunkPriority ordinal ordering is correct (LOW &lt; NORMAL &lt; HIGH &lt; URGENT)</li>
 *   <li>Snapshot includes all key counters</li>
 *   <li>reset() clears telemetry AND per-key records</li>
 *   <li>Multi-threaded recording doesn't lose samples</li>
 * </ul>
 */
class ChunkSystemTest {

    private DefaultChunkSystem<String> system;

    @BeforeEach
    void setUp() {
        this.system = new DefaultChunkSystem<>();
    }

    @Test
    void defaultImplementationIsObservationOnly() {
        assertFalse(system.isActive(), "default system is observation-only");
        assertEquals("DefaultChunkSystem[active=false order=0 before=0 complete=0 success=0 fail=0 mean_ns=0]",
                system.snapshot());
    }

    @Test
    void orderChunksReturnsEmptyForEmptyInput() {
        List<String> result = system.orderChunks(Set.of(), ChunkPriority.NORMAL, 10);
        assertNotNull(result, "result must never be null");
        assertTrue(result.isEmpty());
        assertEquals(1L, system.orderCallCount());
    }

    @Test
    void orderChunksReturnsNullSafeForNullInput() {
        List<String> result = system.orderChunks(null, ChunkPriority.NORMAL, 10);
        assertNotNull(result);
        assertTrue(result.isEmpty());
    }

    @Test
    void orderChunksPreservesIterationOrder() {
        // LinkedHashSet to preserve insertion order across tests
        Set<String> input = new LinkedHashSet<>();
        input.add("chunk-1");
        input.add("chunk-2");
        input.add("chunk-3");
        List<String> result = system.orderChunks(input, ChunkPriority.HIGH, 10);
        assertEquals(List.of("chunk-1", "chunk-2", "chunk-3"), result);
    }

    @Test
    void orderChunksRespectsMaxBatch() {
        Set<String> input = new LinkedHashSet<>();
        for (int i = 0; i < 10; i++) {
            input.add("chunk-" + i);
        }
        List<String> result = system.orderChunks(input, ChunkPriority.NORMAL, 3);
        assertEquals(3, result.size());
        assertEquals("chunk-0", result.get(0));
        assertEquals("chunk-1", result.get(1));
        assertEquals("chunk-2", result.get(2));
    }

    @Test
    void orderChunksMaxBatchLargerThanInputReturnsAll() {
        Set<String> input = new LinkedHashSet<>();
        input.add("a");
        input.add("b");
        List<String> result = system.orderChunks(input, ChunkPriority.URGENT, 100);
        assertEquals(2, result.size());
    }

    @Test
    void orderChunksMaxBatchZeroReturnsEmpty() {
        Set<String> input = Set.of("a", "b");
        List<String> result = system.orderChunks(input, ChunkPriority.NORMAL, 0);
        assertTrue(result.isEmpty());
    }

    @Test
    void onBeforeScheduleRecordsStartNanos() {
        system.onBeforeSchedule("chunk-A", ChunkPriority.HIGH, 1000L);
        assertEquals(1000L, system.startTimeFor("chunk-A"));
        assertEquals(1L, system.beforeCallCount());
    }

    @Test
    void onChunkCompleteRecordsElapsedAndSuccess() {
        system.onBeforeSchedule("chunk-B", ChunkPriority.NORMAL, 1000L);
        system.onChunkComplete("chunk-B", ChunkPriority.NORMAL, 5_000_000L, true);
        assertEquals(5_000_000L, system.elapsedFor("chunk-B"));
        assertEquals(1L, system.successCount());
        assertEquals(0L, system.failureCount());
        assertEquals(5_000_000L, (long) system.meanElapsedNanos());
        // start timestamp should be cleaned up after completion
        assertEquals(0L, system.startTimeFor("chunk-B"));
    }

    @Test
    void onChunkCompleteFailureRecordsFailureNotSuccess() {
        system.onChunkComplete("chunk-C", ChunkPriority.HIGH, 100L, false);
        assertEquals(1L, system.failureCount());
        assertEquals(0L, system.successCount());
        // Failed completions don't contribute to elapsed average
        assertEquals(0.0, system.meanElapsedNanos());
    }

    @Test
    void elapsedForUnknownKeyReturnsZero() {
        assertEquals(0L, system.elapsedFor("never-seen"));
        assertEquals(0L, system.startTimeFor("never-seen"));
    }

    @Test
    void meanElapsedNanosZeroWhenNoSuccesses() {
        assertEquals(0.0, system.meanElapsedNanos());
        system.onChunkComplete("a", ChunkPriority.NORMAL, 100L, false);
        assertEquals(0.0, system.meanElapsedNanos(), "failures don't contribute");
    }

    @Test
    void meanElapsedNanosComputesAverage() {
        system.onChunkComplete("a", ChunkPriority.NORMAL, 100L, true);
        system.onChunkComplete("b", ChunkPriority.NORMAL, 200L, true);
        system.onChunkComplete("c", ChunkPriority.NORMAL, 300L, true);
        assertEquals(200.0, system.meanElapsedNanos(), 0.001);
        assertEquals(3L, system.successCount());
    }

    @Test
    void snapshotIncludesAllKeyCounters() {
        system.orderChunks(Set.of("a", "b"), ChunkPriority.HIGH, 5);
        system.onBeforeSchedule("a", ChunkPriority.HIGH, 100L);
        system.onBeforeSchedule("b", ChunkPriority.HIGH, 200L);
        system.onChunkComplete("a", ChunkPriority.HIGH, 10L, true);
        system.onChunkComplete("b", ChunkPriority.HIGH, 20L, false);
        String snap = system.snapshot();
        assertTrue(snap.contains("order=1"));
        assertTrue(snap.contains("before=2"));
        assertTrue(snap.contains("complete=2"));
        assertTrue(snap.contains("success=1"));
        assertTrue(snap.contains("fail=1"));
    }

    @Test
    void resetClearsAllTelemetry() {
        system.orderChunks(Set.of("a"), ChunkPriority.NORMAL, 1);
        system.onBeforeSchedule("a", ChunkPriority.NORMAL, 100L);
        system.onChunkComplete("a", ChunkPriority.NORMAL, 200L, true);
        system.reset();
        assertEquals(0L, system.orderCallCount());
        assertEquals(0L, system.beforeCallCount());
        assertEquals(0L, system.completeCallCount());
        assertEquals(0L, system.successCount());
        assertEquals(0L, system.failureCount());
        assertEquals(0L, system.elapsedFor("a"));
        assertEquals(0L, system.startTimeFor("a"));
    }

    @Test
    void setActiveTogglesActiveMode() {
        assertFalse(system.isActive());
        system.setActive(true);
        assertTrue(system.isActive());
        system.setActive(false);
        assertFalse(system.isActive());
    }

    @Test
    void chunkPriorityOrdinalOrdering() {
        // Enum declaration order must be LOW < NORMAL < HIGH < URGENT
        assertTrue(ChunkPriority.LOW.ordinal() < ChunkPriority.NORMAL.ordinal());
        assertTrue(ChunkPriority.NORMAL.ordinal() < ChunkPriority.HIGH.ordinal());
        assertTrue(ChunkPriority.HIGH.ordinal() < ChunkPriority.URGENT.ordinal());
        // All four values exist
        assertEquals(4, ChunkPriority.values().length);
    }

    @Test
    void nullKeyDoesNotCrash() {
        // Defensive: vanilla might pass null in edge cases
        assertDoesNotThrow(() -> system.onBeforeSchedule(null, ChunkPriority.NORMAL, 0L));
        assertDoesNotThrow(() -> system.onChunkComplete(null, ChunkPriority.NORMAL, 0L, true));
        assertEquals(0L, system.elapsedFor(null));
        assertEquals(0L, system.startTimeFor(null));
    }

    @Test
    void multiThreadedRecordingNoLostSamples() throws Exception {
        int threads = 8;
        int perThread = 1000;
        ExecutorService exec = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger successes = new AtomicInteger();
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            exec.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        String key = "thread-" + tid + "-chunk-" + i;
                        system.onBeforeSchedule(key, ChunkPriority.NORMAL, System.nanoTime());
                        system.onChunkComplete(key, ChunkPriority.NORMAL, 100L, true);
                        successes.incrementAndGet();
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
        assertEquals(threads * perThread, successes.get());
        assertEquals(threads * perThread, system.successCount());
        assertEquals(threads * perThread, system.completeCallCount());
        assertEquals(threads * perThread, system.beforeCallCount());
    }

    @Test
    void statusMethodReturnsSnapshot() {
        // ChunkSystem.status() default delegates to our snapshot()
        ChunkSystem<String> sysAsInterface = system;
        assertEquals(system.snapshot(), sysAsInterface.status());
    }

    @Test
    void chunkPriorityValuesCoverAllCases() {
        // No future-proof enum values added without explicit intent
        ChunkPriority[] all = ChunkPriority.values();
        assertEquals(4, all.length);
        // All distinct
        Set<ChunkPriority> seen = new HashSet<>();
        for (ChunkPriority p : all) {
            assertTrue(seen.add(p), "duplicate enum value: " + p);
        }
    }
}