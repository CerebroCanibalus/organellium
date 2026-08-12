package team.visceral.cytoplasm.telemetry;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link LatencyTracker} percentile math (pattern from ChunkLifecycleMetrics).
 * Invariants: non-positive samples ignored; percentiles exact on known arrays; empty → 0.0.
 */
class LatencyTrackerTest {

    @Test
    void emptyTrackerReportsZeroAndNa() {
        var tracker = new LatencyTracker();
        assertEquals(0.0, tracker.p50Ms());
        assertEquals("n/a", tracker.format());
        assertTrue(tracker.isEmpty());
    }

    @Test
    void nonPositiveSamplesIgnored() {
        var tracker = new LatencyTracker();
        tracker.addNanos(500, 100); // end <= start -> ignored
        tracker.addSampleNanos(-5);
        assertTrue(tracker.isEmpty());
    }

    @Test
    void singleSampleIsItsOwnPercentile() {
        var tracker = new LatencyTracker();
        tracker.addSampleNanos(2_000_000); // 2ms
        assertEquals(2.0, tracker.p50Ms(), 0.001);
        assertEquals(2.0, tracker.p95Ms(), 0.001);
    }

    @Test
    void medianOfKnownArray() {
        var tracker = new LatencyTracker();
        // 1,2,3,4,5 ms -> median (p50) = 3ms, p95 = 4.8ms (linear interpolation)
        for (long ms : new long[]{1, 2, 3, 4, 5}) {
            tracker.addSampleNanos(ms * 1_000_000L);
        }
        assertEquals(3.0, tracker.p50Ms(), 0.01);
        assertEquals(4.8, tracker.p95Ms(), 0.01);
    }

    @Test
    void clearResets() {
        var tracker = new LatencyTracker();
        tracker.addSampleNanos(1_000_000);
        tracker.clear();
        assertTrue(tracker.isEmpty());
    }
}
