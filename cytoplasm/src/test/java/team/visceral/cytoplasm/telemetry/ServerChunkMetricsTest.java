package team.visceral.cytoplasm.telemetry;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link ServerChunkMetrics} per-phase worldgen telemetry.
 * Invariants: unknown phase names are ignored (no crash); breakdown works with samples;
 * clear resets all phase trackers.
 */
class ServerChunkMetricsTest {

    @Test
    void unknownPhaseIgnored() {
        var metrics = new ServerChunkMetrics("EMPTY", "NOISE", "FULL");
        metrics.recordPhase("NOT_A_PHASE", 1_000_000);
        metrics.recordPhase("NOISE", 5_000_000);
        assertTrue(metrics.phaseBreakdown().contains("NOISE"));
        assertFalse(metrics.phaseBreakdown().contains("NOT_A_PHASE"));
    }

    @Test
    void vanillaStatusesHaveAllTwelve() {
        String[] phases = ServerChunkMetrics.vanillaChunkStatusPhases();
        assertEquals(12, phases.length);
        assertEquals("EMPTY", phases[0]);
        assertEquals("FULL", phases[11]);
        assertTrue(java.util.Arrays.asList(phases).contains("INITIALIZE_LIGHT"));
        assertFalse(java.util.Arrays.asList(phases).contains("LIQUID_CARVERS")); // no existe en 1.21.1
    }

    @Test
    void phaseBreakdownShowsPercentages() {
        var metrics = new ServerChunkMetrics("NOISE", "FEATURES");
        metrics.recordChunkTotal(20_000_000); // 20ms total
        metrics.recordPhase("NOISE", 15_000_000); // 15ms
        metrics.recordPhase("FEATURES", 5_000_000); // 5ms
        String breakdown = metrics.phaseBreakdown();
        assertTrue(breakdown.contains("NOISE=15.00"));
        assertTrue(breakdown.contains("FEATURES=5.00"));
    }

    @Test
    void clearResetsAll() {
        var metrics = new ServerChunkMetrics("NOISE");
        metrics.recordPhase("NOISE", 1_000_000);
        metrics.recordChunkTotal(1_000_000);
        metrics.clear();
        String breakdown = metrics.phaseBreakdown();
        assertTrue(breakdown.contains("no samples"));
    }
}
