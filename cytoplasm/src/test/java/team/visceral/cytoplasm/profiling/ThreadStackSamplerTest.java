package team.visceral.cytoplasm.profiling;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link ThreadStackSampler}.
 * Invariants: start/stop idempotent; sampler records samples while running;
 * stopping ends the background thread.
 */
class ThreadStackSamplerTest {

    @Test
    void startIsIdempotent() throws InterruptedException {
        var sampler = new MixinRuntimeSampler("team.visceral.cytoplasm");
        var threadSampler = new ThreadStackSampler(Thread.currentThread(), sampler, 10);
        threadSampler.start();
        threadSampler.start(); // no-op, must not create a second thread
        assertTrue(threadSampler.isRunning());
        threadSampler.stop();
        assertFalse(threadSampler.isRunning());
    }

    @Test
    void stopWithoutStartIsSafe() {
        var sampler = new MixinRuntimeSampler("team.visceral.cytoplasm");
        var threadSampler = new ThreadStackSampler(Thread.currentThread(), sampler, 10);
        threadSampler.stop(); // no-op
        assertFalse(threadSampler.isRunning());
    }

    @Test
    void samplesAccumulateWhileRunning() throws InterruptedException {
        var sampler = new MixinRuntimeSampler("team.visceral.cytoplasm");
        var threadSampler = new ThreadStackSampler(Thread.currentThread(), sampler, 10);
        threadSampler.start();
        // Burn CPU so the sampling thread captures real stacks.
        long deadline = System.currentTimeMillis() + 300;
        long spin = 0;
        while (System.currentTimeMillis() < deadline) {
            spin += Long.hashCode(spin);
        }
        threadSampler.stop();
        assertTrue(spin >= 0); // keep compiler honest
        assertTrue(sampler.totalSamples() > 0, "expected at least one sample");
    }
}
