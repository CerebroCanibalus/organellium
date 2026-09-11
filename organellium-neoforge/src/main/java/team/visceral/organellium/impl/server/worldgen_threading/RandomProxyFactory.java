// [DELTA] Organellium (2026-09-11) - Module: neoforge
// FASE 2.6.1 — RandomSource proxy that asserts thread-safety before delegating.
package team.visceral.organellium.impl.server.worldgen_threading;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import team.visceral.cytoplasm.scheduler.concurrent.CheckedThreadLocalRandom;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Factory that wraps a vanilla {@link RandomSource} with a thread-safety asserting
 * proxy. The proxy is a no-op when {@link CheckedThreadLocalRandom#isEnabled()}
 * is false — the original random is returned as-is, preserving bit-exact parity
 * with vanilla.
 *
 * <p><b>Innovation vs C2ME:</b> C2ME wraps the random directly (extends
 * {@code LocalRandom} or replaces it) which:
 * <ul>
 *   <li>Alters the bitstream when "fallback" path is taken (silently different seeds)</li>
 *   <li>Crashes the server by default (high availability cost for prod)</li>
 *   <li>Requires all callsites to know about the wrapper type</li>
 * </ul>
 * Our proxy approach is a thin delegation wrapper that:
 * <ul>
 *   <li>Preserves the bitstream exactly (zero randomness drift)</li>
 *   <li>Is opt-in (default OFF = zero overhead, no crash risk)</li>
 *   <li>Is transparent to all callsites (just wraps the field, MC keeps calling random methods)</li>
 * </ul></p>
 *
 * <p>The wrapping is a one-line overhead per random call (a virtual dispatch that
 * HotSpot inlines after JIT warmup) so even when detection is enabled, the cost
 * is dominated by the random number generation itself, not our wrapper.</p>
 */
public final class RandomProxyFactory {
    private static final Logger LOGGER = LogManager.getLogger("Organellium");

    /** Counter of how many vanilla RandomSources we've wrapped. Telemetry only. */
    private static final AtomicLong WRAP_COUNT = new AtomicLong();

    /** Counter of assertion violations observed through the proxy. Telemetry only. */
    private static final AtomicLong ASSERTION_VIOLATIONS = new AtomicLong();

    private RandomProxyFactory() {
    }

    /**
     * Returns a proxy around {@code vanilla} that asserts thread-safety before
     * every method delegation. If detection is disabled, returns the original
     * {@code vanilla} as-is (zero overhead).
     */
    public static RandomSource wrapIfDetectionEnabled(RandomSource vanilla) {
        if (vanilla == null) {
            return null;
        }
        if (!CheckedThreadLocalRandom.getInstance().isEnabled()) {
            return vanilla;
        }
        WRAP_COUNT.incrementAndGet();
        return new AssertingRandomSource(vanilla);
    }

    public static long wrapCount() {
        return WRAP_COUNT.get();
    }

    public static long assertionViolations() {
        return ASSERTION_VIOLATIONS.get();
    }

    /**
     * Thin proxy that asserts thread-safety before each delegation to the wrapped
     * vanilla random. Bit-exact: does not touch the random bits, only adds a
     * thread assertion.
     */
    private static final class AssertingRandomSource implements RandomSource {
        private final RandomSource delegate;

        AssertingRandomSource(RandomSource delegate) {
            this.delegate = delegate;
        }

        private void assertSafe() {
            try {
                CheckedThreadLocalRandom.getInstance().assertThreadSafe();
            } catch (AssertionError e) {
                ASSERTION_VIOLATIONS.incrementAndGet();
                LOGGER.warn("[Organellium] RandomSource accessed from non-worldgen thread: {}",
                        e.getMessage());
                // We do NOT throw — C2ME-style hard crash would take down production servers.
                // Instead, log and proceed (the call returns vanilla-correct bits).
            }
        }

        // ----- RandomSource interface methods (delegation) -----

        @Override
        public RandomSource fork() {
            assertSafe();
            return wrapIfDetectionEnabled(delegate.fork());
        }

        @Override
        public PositionalRandomFactory forkPositional() {
            assertSafe();
            return delegate.forkPositional();
        }

        @Override
        public void setSeed(long seed) {
            assertSafe();
            delegate.setSeed(seed);
        }

        @Override
        public int nextInt() {
            assertSafe();
            return delegate.nextInt();
        }

        @Override
        public int nextInt(int bound) {
            assertSafe();
            return delegate.nextInt(bound);
        }

        @Override
        public int nextInt(int min, int max) {
            assertSafe();
            return delegate.nextInt(min, max);
        }

        @Override
        public long nextLong() {
            assertSafe();
            return delegate.nextLong();
        }

        @Override
        public boolean nextBoolean() {
            assertSafe();
            return delegate.nextBoolean();
        }

        @Override
        public float nextFloat() {
            assertSafe();
            return delegate.nextFloat();
        }

        @Override
        public double nextDouble() {
            assertSafe();
            return delegate.nextDouble();
        }

        @Override
        public double nextGaussian() {
            assertSafe();
            return delegate.nextGaussian();
        }

        @Override
        public void consumeCount(int count) {
            assertSafe();
            delegate.consumeCount(count);
        }
    }
}
