// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.util;

import java.util.function.BooleanSupplier;

/**
 * Lightweight assertion helpers for the FASE 1.A-C scheduler primitives.
 *
 * <p>These checks are always-on (the scheduler runs in production where a
 * broken invariant corrupts chunk state silently). Hot-path assertions
 * should use the {@code assert} keyword (disabled with {@code -da}) — these
 * helpers are for invariants that hold across the entire scheduler
 * lifecycle, not per-call.</p>
 */
public final class StatusAssertions {

    private StatusAssertions() {
    }

    /** Throws {@link AssertionError} if {@code condition} is false. */
    public static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /** Throws {@link AssertionError} if {@code condition} is false, with a formatted message. */
    public static void assertTrue(boolean condition, String format, Object... args) {
        if (!condition) {
            throw new AssertionError(String.format(format, args));
        }
    }

    /**
     * Defers evaluation of {@code supplier} and asserts the result is true.
     * Use when the condition is expensive and may be disabled.
     */
    public static void assertTrueLazy(BooleanSupplier supplier, String message) {
        if (!supplier.getAsBoolean()) {
            throw new AssertionError(message);
        }
    }

    /** Throws {@link AssertionError} if {@code value} is null. */
    public static <T> T assertNotNull(T value, String message) {
        if (value == null) {
            throw new AssertionError(message);
        }
        return value;
    }
}