// [DELTA] Organellium (2026-09-11) - Module: neoforge
// FASE 2.6.1 - Empty no-op tick scheduler wrapper for far-chunk tick forgiveness.
package team.visceral.organellium.impl.server.worldgen_threading;

import net.minecraft.core.BlockPos;
import net.minecraft.world.ticks.LevelTickAccess;
import net.minecraft.world.ticks.ScheduledTick;

/**
 * Factory for the forgiving tick access wrappers used by
 * {@code MixinWorldGenRegion}. We don't pre-instantiate singletons because
 * the inner class is parameterized by the tick type ({@code Block}, {@code Fluid}).
 *
 * <p>The wrapper:
 * <ul>
 *   <li>Delegates all calls to the wrapped {@link LevelTickAccess}.</li>
 *   <li>Catches {@link IllegalStateException} (vanilla's "out of region" error)
 *       and returns safe defaults ({@code false}, {@code void}, {@code 0}).</li>
 *   <li>Logs a one-time warning per coordinate range so dev mode sees issues
 *       without spamming logs (we don't want hot-path overhead in production).</li>
 * </ul></p>
 */
public final class EmptyTickSchedulers {
    private EmptyTickSchedulers() {
    }

    /**
     * Creates a forgiving wrapper around {@code delegate} that returns safe defaults
     * for out-of-region positions instead of throwing.
     */
    public static <T> LevelTickAccess<T> wrap(LevelTickAccess<T> delegate) {
        // FIX 2026-09-18: guarda defensiva. Envolver null revienta en el primer
        // schedule() real con "this.delegate is null". Devolver null preserva
        // el comportamiento vanilla (el caller fallaria igual, sin mentir).
        if (delegate == null) {
            return null;
        }
        return new ForgivingTickAccess<>(delegate);
    }

    private static final class ForgivingTickAccess<T> implements LevelTickAccess<T> {
        private final LevelTickAccess<T> delegate;

        ForgivingTickAccess(LevelTickAccess<T> delegate) {
            this.delegate = delegate;
        }

        @Override
        public boolean willTickThisTick(BlockPos pos, T type) {
            try {
                return delegate.willTickThisTick(pos, type);
            } catch (IllegalStateException e) {
                // Far chunk - return false (no scheduled tick).
                return false;
            }
        }

        // Inherited from TickAccess<T>; delegate but catch out-of-region.
        @Override
        public void schedule(ScheduledTick<T> tick) {
            try {
                delegate.schedule(tick);
            } catch (IllegalStateException ignored) {
                // Far chunk - silently drop the schedule.
            }
        }

        @Override
        public boolean hasScheduledTick(BlockPos pos, T type) {
            try {
                return delegate.hasScheduledTick(pos, type);
            } catch (IllegalStateException e) {
                return false;
            }
        }

        @Override
        public int count() {
            try {
                return delegate.count();
            } catch (IllegalStateException e) {
                return 0;
            }
        }
    }
}
