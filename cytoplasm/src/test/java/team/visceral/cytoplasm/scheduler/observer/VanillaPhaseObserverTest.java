// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.observer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for FASE 1.F.5 — VanillaPhaseObserver (observation-only registry).
 *
 * <p>Pure JUnit (no Minecraft). Verifies:
 * <ul>
 *   <li>enable/disable toggles recording</li>
 *   <li>disabled path is a no-op</li>
 *   <li>singleton identity</li>
 *   <li>per-phase auto-registration + statsFor() never returns null</li>
 *   <li>percentile calculations against a deterministic dataset</li>
 *   <li>multi-threaded recording doesn't lose samples</li>
 *   <li>reset() clears per-phase samples</li>
 *   <li>report() formats include name + percentiles + count</li>
 * </ul>
 */
class VanillaPhaseObserverTest {

    private VanillaPhaseObserver observer;

    @BeforeEach
    void setUp() {
        this.observer = VanillaPhaseObserver.getInstance();
        this.observer.reset();
        this.observer.disable();
    }

    @AfterEach
    void tearDown() {
        this.observer.reset();
        this.observer.disable();
    }

    @Test
    void singletonIdentity() {
        VanillaPhaseObserver a = VanillaPhaseObserver.getInstance();
        VanillaPhaseObserver b = VanillaPhaseObserver.getInstance();
        assertSame(a, b, "getInstance must return the same object");
    }

    @Test
    void disabledByDefault() {
        assertFalse(observer.isEnabled(), "observer starts disabled");
    }

    @Test
    void enableDisableTogglesRecording() {
        observer.enable();
        assertTrue(observer.isEnabled());
        observer.disable();
        assertFalse(observer.isEnabled());
    }

    @Test
    void disabledRecordingIsNoOp() {
        observer.recordNanos("BIOMES", 5_000_000L); // 5ms — must NOT be recorded
        assertEquals(0, observer.statsFor("BIOMES").count(),
                "disabled observer must record nothing");
    }

    @Test
    void autoRegistersOnFirstObservation() {
        observer.enable();
        observer.recordNanos("NOISE", 10_000_000L);
        assertEquals(1, observer.phaseCount(), "phase auto-registers on first record");
        assertEquals(1, observer.statsFor("NOISE").count());
    }

    @Test
    void statsForUnknownPhaseIsEmptyNotNull() {
        observer.enable();
        PhaseStats stats = observer.statsFor("UNOBSERVED");
        assertNotNull(stats, "statsFor must never return null");
        assertEquals(0, stats.count());
        assertEquals(0.0, stats.p50Ms());
    }

    @Test
    void emptyAndNegativeNanosAreIgnored() {
        observer.enable();
        observer.recordNanos("SURFACE", 0L);
        observer.recordNanos("SURFACE", -100L);
        assertEquals(0, observer.statsFor("SURFACE").count());
    }

    @Test
    void percentileCalculationDeterministic() {
        observer.enable();
        // 100 samples: 1ms, 2ms, ..., 100ms (in nanos)
        for (int i = 1; i <= 100; i++) {
            observer.recordNanos("CARVERS", i * 1_000_000L);
        }
        PhaseStats stats = observer.statsFor("CARVERS");
        assertEquals(100, stats.count());
        // p50 = 50.5ms (between 50th and 51st of 100 samples)
        assertEquals(50.5, stats.p50Ms(), 0.5);
        // p99 = ~99ms (between 99th and 100th)
        assertEquals(99.5, stats.p99Ms(), 1.0);
    }

    @Test
    void multiThreadedRecordingNoLostSamples() throws Exception {
        observer.enable();
        int threads = 8;
        int perThread = 1000;
        ExecutorService exec = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            exec.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        observer.recordNanos("FEATURES", 1_000L + i);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS), "all threads finished");
        exec.shutdown();
        assertEquals(threads * perThread, observer.statsFor("FEATURES").count(),
                "no samples lost under concurrency");
    }

    @Test
    void resetClearsSamplesAndRegistrations() {
        observer.enable();
        observer.recordNanos("BIOMES", 5_000_000L);
        observer.recordNanos("NOISE", 10_000_000L);
        assertEquals(2, observer.phaseCount());
        observer.reset();
        assertEquals(0, observer.statsFor("BIOMES").count());
        assertEquals(0, observer.statsFor("NOISE").count());
        assertEquals(0, observer.phaseCount(),
                "reset clears BOTH samples and phase registrations");
        assertEquals("(no phases observed)", observer.report(),
                "post-reset observer behaves as freshly constructed");
    }

    @Test
    void allStatsSortedByName() {
        observer.enable();
        observer.recordNanos("SURFACE", 1_000_000L);
        observer.recordNanos("BIOMES", 1_000_000L);
        observer.recordNanos("NOISE", 1_000_000L);
        List<PhaseStats> all = observer.allStats();
        assertEquals(3, all.size());
        assertEquals("BIOMES", all.get(0).name());
        assertEquals("NOISE", all.get(1).name());
        assertEquals("SURFACE", all.get(2).name());
    }

    @Test
    void reportDisabledContainsMessage() {
        observer.disable();
        assertEquals("(observer disabled)", observer.report());
    }

    @Test
    void reportEmptyContainsMessage() {
        observer.enable();
        assertEquals("(no phases observed)", observer.report());
    }

    @Test
    void reportIncludesAllPhases() {
        observer.enable();
        observer.recordNanos("BIOMES", 5_000_000L);
        observer.recordNanos("NOISE", 10_000_000L);
        String report = observer.report();
        assertTrue(report.contains("VanillaPhaseObserver[2 phases]"));
        assertTrue(report.contains("name=BIOMES"));
        assertTrue(report.contains("name=NOISE"));
        assertTrue(report.contains("p50="));
        assertTrue(report.contains("n=1"));
    }
}
