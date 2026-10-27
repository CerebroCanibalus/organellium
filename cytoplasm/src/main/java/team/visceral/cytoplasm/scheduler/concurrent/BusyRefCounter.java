// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.concurrent;

import team.visceral.cytoplasm.scheduler.util.StatusAssertions;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Reference counter that fires listeners when it transitions to zero.
 *
 * <p>Cleaner alternative to {@code com.ishland.flowsched.scheduler.BusyRefCounter}
 * which uses {@code synchronized} on every operation. Under the FASE 1.C
 * scheduler, hundreds of workers decrement concurrently on chunk unload.</p>
 *
 * <p>Listeners:</p>
 * <ul>
 *   <li>{@link #addListener(Runnable)} fires once, the next time the counter
 *       reaches zero. Useful for "all dependents done" notifications.</li>
 *   <li>{@link #addListenerOnce(Runnable)} fires exactly once ever for the
 *       lifetime of this counter. Useful for "all work flushed" cleanup.</li>
 * </ul>
 *
 * <p>Listeners run OUTSIDE the lock, on the calling thread that performed
 * the decrement-to-zero. Exceptions thrown by listeners are caught and
 * logged to {@code System.err} — they never propagate to the caller.</p>
 *
 * <p><b>Why AtomicLong, not LongAdder</b>: we need atomic check-and-decrement
 * to detect the zero transition. LongAdder does not expose this; the
 * split ({@code sum()} then {@code decrement()}) has a TOCTOU race.
 * AtomicLong's {@code getAndDecrement} is exactly the primitive we need.</p>
 */
public class BusyRefCounter {

    private final AtomicLong counter = new AtomicLong();

    /** Suppressible; set on first decrement that lands at zero. */
    private volatile Runnable onCompleteNext;
    /** One-shot listener; consumed on first zero-transition. */
    private volatile Runnable onCompleteOnce;

    private static final VarHandle VH_NEXT;
    private static final VarHandle VH_ONCE;
    static {
        try {
            VH_NEXT = MethodHandles.lookup().findVarHandle(
                    BusyRefCounter.class, "onCompleteNext", Runnable.class);
            VH_ONCE = MethodHandles.lookup().findVarHandle(
                    BusyRefCounter.class, "onCompleteOnce", Runnable.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** True when the counter has zero references outstanding. */
    public boolean isBusy() {
        return counter.get() != 0;
    }

    /**
     * Registers a one-shot listener that fires the next time the counter
     * reaches zero. If the counter is already zero, the listener runs
     * immediately on the calling thread.
     */
    public void addListener(Runnable listener) {
        Objects.requireNonNull(listener);
        if (!isBusy()) {
            // Counter is already zero — run the listener now to avoid
            // missing the notification.
            safeRun(listener);
            return;
        }
        // Install listener. If a concurrent decrement-to-zero wins, it will
        // CAS our listener out and run it. If we lose the CAS to another
        // listener (caller bug — double-register), we overwrite with ours.
        Runnable prev = (Runnable) VH_NEXT.getAndSet(this, listener);
        // If counter was zero when we installed, fire immediately. The race
        // window is small; if a concurrent decrement-to-zero beat us, it
        // already fired whatever was there before (and didn't see our new
        // listener) — re-check.
        if (!isBusy()) {
            Runnable installed = (Runnable) VH_NEXT.getAndSet(this, null);
            if (installed != null) {
                safeRun(installed);
            }
        }
        // prev is the listener we replaced; callers must not double-register.
    }

    /**
     * Registers a permanent one-shot listener. Fires exactly once on the
     * first zero-transition. Subsequent transitions are silent.
     */
    public void addListenerOnce(Runnable listener) {
        Objects.requireNonNull(listener);
        boolean installed = VH_ONCE.compareAndSet(this, null, listener);
        if (!installed) {
            // Already had a listener — drop this one (idempotent contract).
            return;
        }
        if (!isBusy()) {
            // Counter is already zero; fire immediately.
            Runnable captured = (Runnable) VH_ONCE.getAndSet(this, null);
            if (captured != null) {
                safeRun(captured);
            }
        }
    }

    /** Adds one to the counter. */
    public void incrementRefCount() {
        counter.incrementAndGet();
    }

    /**
     * Subtracts one from the counter. Fires registered listeners when the
     * counter transitions from 1 to 0. Throws {@link AssertionError} if the
     * counter was already zero (underflow).
     */
    public void decrementRefCount() {
        long prev = counter.getAndDecrement();
        StatusAssertions.assertTrue(prev > 0, "BusyRefCounter underflow (counter was " + prev + ")");
        if (prev == 1) {
            // Exactly the transition 1 -> 0 — drain listeners atomically.
            Runnable next = (Runnable) VH_NEXT.getAndSet(this, null);
            Runnable once = (Runnable) VH_ONCE.getAndSet(this, null);
            if (next != null) {
                safeRun(next);
            }
            if (once != null) {
                safeRun(once);
            }
        }
    }

    private static void safeRun(Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            // Listeners must not corrupt the counter state. Log and swallow.
            System.err.println("[BusyRefCounter] listener threw: " + t);
        }
    }
}