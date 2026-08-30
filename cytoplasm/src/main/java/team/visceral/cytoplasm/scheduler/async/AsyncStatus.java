// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.async;

import team.visceral.cytoplasm.scheduler.ticket.TicketType;
import team.visceral.cytoplasm.scheduler.util.Cancellable;

import java.util.concurrent.CompletableFuture;

/**
 * A stage in an {@link AsyncHolder}'s lifecycle.
 *
 * <p>Each holder advances through a sequence of statuses (e.g. EMPTY ->
 * STRUCTURE -> BIOMES -> NOISE -> ... -> FULL for chunk generation). Each
 * status owns the logic that produces it: given a context, run the upgrade
 * and return a future that signals completion. The future can be cancelled
 * via the {@link Cancellable} parameter.</p>
 *
 * <p>Inspired by FlowSched's {@code ItemStatus} but trimmed: no enum-like
 * {@code ordinal()} / {@code getAllStatuses()} (we don't need it — the
 * scheduler queries each holder for its current status, not the index).</p>
 *
 * @param <Ctx> context type (e.g. chunk + world context). Pure data —
 *             implementations may capture whatever they need.
 */
public interface AsyncStatus<Ctx> {

    /** Stable identifier (used for logging and equality checks). */
    String name();

    /**
     * Run the upgrade to THIS status. The returned future must complete
     * normally when the work is done, or complete exceptionally on failure
     * (the scheduler will apply its {@code ExceptionAction}).
     *
     * @param ctx         the context (typically chunk + world data)
     * @param cancellable cancellation token; implementations must honour it
     *                    by completing the future with
     *                    {@link java.util.concurrent.CancellationException}
     */
    CompletableFuture<Void> upgrade(Ctx ctx, Cancellable cancellable);

    /**
     * What tickets must be satisfied BEFORE this status can run. The
     * scheduler collects these on the holder; the upgrade only fires once
     * all DEPENDENCY tickets are consumed.
     */
    TicketType ticketTypeForDependencies();

    /**
     * Convenience for status transitions that need no context (e.g. logging).
     * Returns {@link TicketType#DEPENDENCY} by default.
     */
    default TicketType defaultTicketType() {
        return TicketType.DEPENDENCY;
    }
}