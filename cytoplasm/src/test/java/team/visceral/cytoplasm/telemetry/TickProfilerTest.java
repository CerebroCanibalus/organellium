package team.visceral.cytoplasm.telemetry;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link TickProfiler} TPS/MSPT math.
 * Invariants: empty profiler reports 0; ticks accumulate; reset clears; begin/end pairing enforced.
 */
class TickProfilerTest {

    @Test
    void emptyProfilerReportsZero() {
        var profiler = new TickProfiler();
        assertEquals(0, profiler.tickCount());
        assertEquals(0.0, profiler.averageMsptMs());
        assertEquals(0.0, profiler.worstMsptMs());
    }

    @Test
    void beginEndPairingEnforced() {
        var profiler = new TickProfiler();
        assertThrows(IllegalStateException.class, profiler::endTick);
        profiler.beginTick();
        assertThrows(IllegalStateException.class, profiler::beginTick);
        profiler.endTick();
    }

    @Test
    void ticksAccumulate() {
        var profiler = new TickProfiler();
        for (int i = 0; i < 10; i++) {
            profiler.beginTick();
            profiler.endTick();
        }
        assertEquals(10, profiler.tickCount());
    }

    @Test
    void resetClears() {
        var profiler = new TickProfiler();
        for (int i = 0; i < 5; i++) {
            profiler.beginTick();
            profiler.endTick();
        }
        profiler.reset();
        assertEquals(0, profiler.tickCount());
    }

    @Test
    void reportIsHumanReadable() {
        var profiler = new TickProfiler();
        for (int i = 0; i < 3; i++) {
            profiler.beginTick();
            profiler.endTick();
        }
        assertTrue(profiler.report().startsWith("TPS="));
    }
}
