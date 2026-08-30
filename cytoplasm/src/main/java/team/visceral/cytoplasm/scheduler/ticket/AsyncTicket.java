// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.ticket;

import team.visceral.cytoplasm.scheduler.util.StatusAssertions;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Objects;

/**
 * A callback attached to an {@code AsyncHolder} representing an unsatisfied
 * dependency.
 *
 * <p>Each ticket has a {@link #consumptions()} counter: the callback only
 * fires after the counter reaches zero. This lets a holder track multiple
 * "things to wait for" with a single ticket — e.g. wait for BIOMES to
 * complete on this chunk AND its 4 cardinal neighbours (5 consumptions).</p>
 *
 * <p>Thread-safe via {@link VarHandle} atomic decrement. Inspired by
 * FlowSched's {@code ItemTicket} but simpler (no {@code getSource} chaos,
 * no RxJava coupling).</p>
 */
public class AsyncTicket {

    private static final VarHandle VH_CONSUMPTIONS;
    static {
        try {
            VH_CONSUMPTIONS = MethodHandles.lookup().findVarHandle(
                    AsyncTicket.class, "consumptions", int.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final TicketType type;
    private final Object source;
    private final Runnable callback;
    @SuppressWarnings("unused") // accessed via VH
    private volatile int consumptions;

    public AsyncTicket(TicketType type, Object source, Runnable callback) {
        this(type, source, callback, 1);
    }

    public AsyncTicket(TicketType type, Object source, Runnable callback, int consumptions) {
        this.type = Objects.requireNonNull(type, "type");
        this.source = Objects.requireNonNull(source, "source");
        this.callback = Objects.requireNonNull(callback, "callback");
        StatusAssertions.assertTrue(consumptions > 0, "consumptions must be positive, got " + consumptions);
        this.consumptions = consumptions;
    }

    public TicketType type() {
        return type;
    }

    public Object source() {
        return source;
    }

    /** Current consumption count. Never negative. */
    public int consumptions() {
        return (int) VH_CONSUMPTIONS.getAcquire(this);
    }

    /**
     * Decrement the consumption counter. When it reaches zero, the
     * callback fires (synchronously on the calling thread).
     */
    public void consumeCallback() {
        int prev = (int) VH_CONSUMPTIONS.getAndAdd(this, -1);
        StatusAssertions.assertTrue(prev > 0, "consumeCallback underflow");
        if (prev == 1) {
            // Last consumption — fire the callback.
            try {
                callback.run();
            } catch (Throwable t) {
                System.err.println("[AsyncTicket] callback threw: " + t);
            }
        }
    }

    /**
     * Convenience: consume multiple times at once. Equivalent to calling
     * {@link #consumeCallback()} {@code n} times.
     */
    public void consumeCallbackMany(int n) {
        if (n <= 0) return;
        int prev = (int) VH_CONSUMPTIONS.getAndAdd(this, -n);
        StatusAssertions.assertTrue(prev >= n, "consumeCallbackMany underflow");
        if (prev == n) {
            try {
                callback.run();
            } catch (Throwable t) {
                System.err.println("[AsyncTicket] callback threw: " + t);
            }
        }
    }
}