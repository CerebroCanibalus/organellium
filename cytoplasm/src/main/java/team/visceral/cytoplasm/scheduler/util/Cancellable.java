// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.util;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Objects;

/**
 * Single-use cancellation token, lock-free via {@link VarHandle}.
 *
 * <p>State machine:</p>
 * <pre>
 *      setup(null)
 *        |
 *        v
 *      IDLE ---cancel()---> CANCELLED (run onCancel callback)
 *        |
 *        +----- complete() ---> COMPLETED (silently)
 * </pre>
 *
 * <p>Three states: {@code null} (idle), {@link #CANCELLED} (cancelled with
 * callback), {@link #COMPLETED} (finished without cancellation). Transitions
 * use {@code weakCompareAndSetRelease} for low overhead; if the CAS loses,
 * we loop (no spin budget needed — at most a handful of contenders).</p>
 *
 * <p><b>Edge case fix vs FlowSched</b>: if {@link #setup} is called when the
 * state is already {@code CANCELLED} (cancellation raced ahead), the setup
 * callback is invoked immediately rather than silently dropped. This prevents
 * the "registered a callback but cancellation already fired" data loss
 * reported in FlowSched issues.</p>
 */
public class Cancellable {

    /** Sentinel: the token was cancelled. */
    public static final Runnable CANCELLED = () -> {};
    /** Sentinel: the token completed normally. */
    public static final Runnable COMPLETED = () -> {};

    @SuppressWarnings("unused") // accessed via VH
    private volatile Runnable onCancel = null;

    private static final VarHandle VH_ON_CANCEL;
    static {
        try {
            VH_ON_CANCEL = MethodHandles.lookup().findVarHandle(
                    Cancellable.class, "onCancel", Runnable.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /**
     * Registers a callback to run if {@link #cancel()} is called before
     * {@link #complete()}. If the token is already cancelled, the callback
     * runs immediately on the calling thread.
     */
    public void setup(Runnable onCancel) {
        Objects.requireNonNull(onCancel, "onCancel callback");
        Runnable witness = (Runnable) VH_ON_CANCEL.get(this);
        if (witness == CANCELLED) {
            // Edge case: cancellation beat us. Run the callback now to avoid
            // dropping the cleanup work (FlowSched bug fix).
            onCancel.run();
            return;
        }
        StatusAssertions.assertTrue(witness != COMPLETED,
                "Cancellable: setup() called after complete()");
        // CAS our callback in. If a concurrent complete()/cancel() wins, retry.
        while (true) {
            if (VH_ON_CANCEL.compareAndSet(this, witness, onCancel)) {
                return;
            }
            // CAS lost — re-read state.
            witness = (Runnable) VH_ON_CANCEL.get(this);
            if (witness == CANCELLED) {
                onCancel.run();
                return;
            }
            if (witness == COMPLETED) {
                throw new AssertionError("Cancellable: setup() raced with complete()");
            }
            // witness is now a previously-registered callback — caller bug
            // (double-setup). Replace anyway since the new one is what they want.
        }
    }

    /**
     * Marks the token as completed (normal finish). Returns true if this
     * call won the transition (i.e. the token was previously idle).
     */
    public boolean complete() {
        while (true) {
            Runnable witness = (Runnable) VH_ON_CANCEL.getAcquire(this);
            if (witness == CANCELLED || witness == COMPLETED) {
                return false;
            }
            if (VH_ON_CANCEL.weakCompareAndSetRelease(this, witness, COMPLETED)) {
                return true;
            }
        }
    }

    /**
     * Marks the token as cancelled, invoking any registered callback.
     * Returns true if this call won the transition.
     */
    public boolean cancel() {
        while (true) {
            Runnable witness = (Runnable) VH_ON_CANCEL.get(this);
            if (witness == CANCELLED || witness == COMPLETED) {
                return false;
            }
            if (VH_ON_CANCEL.weakCompareAndSetRelease(this, witness, CANCELLED)) {
                if (witness != null) {
                    // Acquire fence ensures we see all writes the callback
                    // depends on (FlowSched does this; we keep it).
                    VarHandle.acquireFence();
                    try {
                        witness.run();
                    } catch (Throwable t) {
                        System.err.println("[Cancellable] onCancel callback threw: " + t);
                    }
                }
                return true;
            }
        }
    }

    /** True if {@link #cancel()} has been called and won the transition. */
    public boolean isCancelled() {
        return VH_ON_CANCEL.getAcquire(this) == CANCELLED;
    }

    /** True if {@link #complete()} has been called and won the transition. */
    public boolean isCompleted() {
        return VH_ON_CANCEL.getAcquire(this) == COMPLETED;
    }

    /** True if neither transition has occurred yet. */
    public boolean isIdle() {
        return VH_ON_CANCEL.getAcquire(this) == null;
    }
}