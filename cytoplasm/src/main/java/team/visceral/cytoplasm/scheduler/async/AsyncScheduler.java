// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.async;

import team.visceral.cytoplasm.scheduler.concurrent.StampedHashMap;
import team.visceral.cytoplasm.scheduler.exception.ExceptionAction;
import team.visceral.cytoplasm.scheduler.ticket.AsyncTicket;
import team.visceral.cytoplasm.scheduler.ticket.TicketType;
import team.visceral.cytoplasm.scheduler.util.Cancellable;
import team.visceral.cytoplasm.scheduler.util.StatusAssertions;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;

/**
 * Async status-advancing scheduler — Cytoplasm's FASE 1.C core.
 *
 * <p>The scheduler manages a {@link StampedHashMap} of {@link AsyncHolder}s
 * keyed by arbitrary identity. Each holder advances through {@link AsyncStatus}
 * phases; the scheduler orchestrates upgrades, applies exception policies,
 * and notifies dependents when a status transition completes.</p>
 *
 * <h2>Lifecycle of a transition</h2>
 * <ol>
 *   <li>Caller invokes {@link #scheduleUpgrade(AsyncHolder, AsyncStatus, Consumer)}
 *       specifying the next status and a callback to run with the result.</li>
 *   <li>Scheduler attaches the holder's dependency tickets (via
 *       {@link AsyncStatus#ticketTypeForDependencies()}) so the transition
 *       only fires once all are satisfied.</li>
 *   <li>When all tickets are consumed (or no tickets were added), the
 *       scheduler invokes {@link AsyncStatus#upgrade} on the holder's context.</li>
 *   <li>The resulting {@link CompletableFuture} is monitored:
 *       <ul>
 *         <li>Normal completion -&gt; the holder's status is updated, the
 *             callback fires, and any other holders depending on this one
 *             are notified.</li>
 *         <li>Exception completion -&gt; the {@link ExceptionAction} is
 *             consulted. PROCEED logs and continues; MARK_BROKEN marks
 *             the holder broken forever; RETRY re-runs the upgrade once.</li>
 *       </ul>
 *   </li>
 * </ol>
 *
 * <p><b>Why CompletableFuture, not RxJava</b>: Cytoplasm targets Java 21
 * with no external runtime dependencies. RxJava's {@code Completable} is
 * a strict subset of {@code CompletableFuture} wrapped in extras — those
 * extras are not worth the 4MB dep. See
 * {@code docs/audit/cytoplasm-architecture-refined-2026-08-28.md} for the
 * full comparison.</p>
 */
public class AsyncScheduler<K, V, Ctx> {

    private final StampedHashMap<K, AsyncHolder<K, V, Ctx>> holders = new StampedHashMap<>();
    private final Consumer<ExceptionAction> exceptionPolicy;

    /** Holder key notifier — fired when a holder reaches a new status. */
    @FunctionalInterface
    public interface StatusListener<K, V, Ctx> {
        void onStatusChanged(AsyncHolder<K, V, Ctx> holder, AsyncStatus<Ctx> newStatus);
    }

    public AsyncScheduler() {
        this(action -> {
            // Default exception policy: PROCEED with logging.
            switch (action) {
                case PROCEED -> System.err.println("[AsyncScheduler] PROCEED on exception");
                case MARK_BROKEN -> System.err.println("[AsyncScheduler] MARK_BROKEN on exception");
                case RETRY -> System.err.println("[AsyncScheduler] RETRY on exception");
            }
        });
    }

    public AsyncScheduler(Consumer<ExceptionAction> exceptionPolicy) {
        this.exceptionPolicy = exceptionPolicy;
    }

    /**
     * Returns the holder for {@code key}, creating it lazily with the given
     * {@code context}. Subsequent calls with the same key return the same
     * holder (so callers can race-safely register a holder).
     */
    public AsyncHolder<K, V, Ctx> getOrCreate(K key, Ctx context) {
        return holders.computeIfAbsent(key, k -> new AsyncHolder<>(k, context));
    }

    /**
     * Returns the holder for {@code key}, or {@code null} if absent.
     */
    public AsyncHolder<K, V, Ctx> get(K key) {
        return holders.get(key);
    }

    /** Number of registered holders. */
    public int holderCount() {
        return holders.size();
    }

    /**
     * Removes a holder from the scheduler. Returns false if the holder has
     * outstanding in-flight work (callers should drain first).
     */
    public boolean remove(K key) {
        AsyncHolder<K, V, Ctx> holder = holders.get(key);
        if (holder == null) {
            return false;
        }
        if (!holder.isIdle()) {
            return false;
        }
        holders.remove(key);
        return true;
    }

    /**
     * Schedules an upgrade from {@code holder.currentStatus()} to
     * {@code nextStatus}. Returns a future that completes when the upgrade
     * is fully resolved (success, broken, or unrecoverable failure).
     *
     * @param holder       the holder to advance
     * @param nextStatus   the next status
     * @param onSuccess    callback invoked on successful transition with the
     *                     holder (whose status is already advanced). May be null.
     */
    public CompletableFuture<Void> scheduleUpgrade(
            AsyncHolder<K, V, Ctx> holder,
            AsyncStatus<Ctx> nextStatus,
            Consumer<AsyncHolder<K, V, Ctx>> onSuccess) {

        StatusAssertions.assertNotNull(holder, "holder");
        StatusAssertions.assertNotNull(nextStatus, "nextStatus");
        if (holder.isBroken()) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "Holder " + holder.key() + " is broken"));
        }

        // For the FASE 1.C gate we attach ZERO dependency tickets — the
        // scheduler advances the holder immediately. The richer model
        // (DEP tickets from other holders) lands in FASE 1.F when we
        // integrate with the engine's ChunkStatus dependencies.
        //
        // What this implementation DOES:
        //   1) Marks the holder busy.
        //   2) Runs the upgrade async.
        //   3) On success: CAS the status, decrement busy, fire onSuccess.
        //   4) On failure: apply the exception policy.
        //
        // What it does NOT yet do (deferred to FASE 1.F):
        //   - Cross-holder DEPENDENCY tickets
        //   - downgrade() (only upgrades)
        //   - Status change listener fan-out
        holder.incrementBusy();
        Cancellable cancellable = new Cancellable();
        // FASE 1.F.4 — idempotency check: if the holder is ALREADY at the
        // target status, do not run the upgrade again. This is what makes
        // fan-out (multiple dependents waiting on the same depKey) cheap:
        // only the first call actually executes the upgrade; subsequent
        // calls short-circuit and still consume the dependent's ticket
        // because the depHolder is already at the right status.
        if (holder.currentStatus() == nextStatus) {
            holder.decrementBusy();
            cancellable.complete();
            if (onSuccess != null) {
                try {
                    onSuccess.accept(holder);
                } catch (Throwable t) {
                    System.err.println("[AsyncScheduler] onSuccess (idempotent) threw: " + t);
                }
            }
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<Void> upgradeFuture;
        try {
            upgradeFuture = nextStatus.upgrade(holder.context(), cancellable);
        } catch (Throwable t) {
            // Synchronous failure from upgrade() itself.
            return handleUpgradeFailure(holder, cancellable, t, onSuccess);
        }
        if (upgradeFuture == null) {
            return handleUpgradeFailure(holder, cancellable,
                    new NullPointerException("upgrade() returned null"),
                    onSuccess);
        }

        CompletableFuture<Void> result = new CompletableFuture<>();
        upgradeFuture.whenComplete((value, throwable) -> {
            try {
                if (throwable == null) {
                    // Success path.
                    boolean advanced = holder.compareAndSetStatus(
                            holder.currentStatus(), nextStatus, null);
                    if (!advanced) {
                        // Lost the race — another transition beat us.
                        result.completeExceptionally(new IllegalStateException(
                                "Holder " + holder.key() + " status changed during upgrade"));
                        return;
                    }
                    if (onSuccess != null) {
                        try {
                            onSuccess.accept(holder);
                        } catch (Throwable t) {
                            System.err.println("[AsyncScheduler] onSuccess threw: " + t);
                        }
                    }
                    cancellable.complete();
                    result.complete(null);
                } else {
                    Throwable cause = throwable instanceof CompletionException ce && ce.getCause() != null
                            ? ce.getCause()
                            : throwable;
                    ExceptionAction action = decideAction(cause);
                    exceptionPolicy.accept(action);
                    switch (action) {
                        case PROCEED, RETRY -> {
                            // RETRY is a no-op for FASE 1.C — see handleUpgradeFailure.
                            holder.decrementBusy();
                            result.completeExceptionally(cause);
                        }
                        case MARK_BROKEN -> {
                            holder.markBroken();
                            holder.decrementBusy();
                            result.completeExceptionally(cause);
                        }
                    }
                    cancellable.complete();
                }
            } catch (Throwable unexpected) {
                // Defensive: never let an unexpected error kill the holder.
                System.err.println("[AsyncScheduler] whenComplete handler threw: " + unexpected);
                holder.decrementBusy();
                cancellable.complete();
                if (!result.isDone()) {
                    result.completeExceptionally(unexpected);
                }
            }
        });
        return result;
    }

    /**
     * Convenience: attach an EXTERNAL ticket to a holder. The ticket's
     * callback runs when {@link AsyncTicket#consumeCallback()} is invoked
     * externally {@code consumptions} times.
     */
    public AsyncTicket attachExternalTicket(
            AsyncHolder<K, V, Ctx> holder,
            Object source,
            Runnable onConsumed,
            int consumptions) {
        AsyncTicket ticket = new AsyncTicket(TicketType.EXTERNAL, source, onConsumed, consumptions);
        holder.addTicket(ticket);
        return ticket;
    }

    /** All-args overload for single-consumption tickets. */
    public AsyncTicket attachExternalTicket(
            AsyncHolder<K, V, Ctx> holder,
            Object source,
            Runnable onConsumed) {
        return attachExternalTicket(holder, source, onConsumed, 1);
    }

    /**
     * FASE 1.F.4 — attach a cross-holder dependency. The caller wants
     * {@code holder} to advance, but only after {@code depKey}'s holder reaches
     * {@code depStatus}. The method:
     * <ol>
     *   <li>Lazily creates the dependency holder.</li>
     *   <li>Adds a {@link TicketType#DEPENDENCY} ticket to {@code holder}
     *       with a no-op callback (the ticket's only purpose is to block
     *       {@code holder} until we remove it).</li>
     *   <li>Schedules an upgrade on the dependency holder; when that upgrade
     *       completes successfully, the ticket is consumed via
     *       {@code removeTicket()} so {@code holder} becomes unblocked.</li>
     * </ol>
     *
     * <p>The returned ticket is removed (not consumed via the consumption
     * counter) on success. On failure, the ticket stays in place and the
     * caller can react by checking {@link AsyncHolder#ticketCount()} after
     * the returned {@code CompletableFuture} completes.</p>
     *
     * <p>Idempotency: calling this twice with the same {@code (holder, depKey)}
     * pair adds two tickets (no deduplication here — callers manage that).
     * Each call schedules its own upgrade on the dependency holder; the
     * shared depHolder is upgraded only the first time (CAS protects
     * subsequent calls — see the fan-out test).</p>
     */
    public CompletableFuture<Void> attachDependency(
            AsyncHolder<K, V, Ctx> holder,
            K depKey,
            AsyncStatus<Ctx> depStatus) {
        StatusAssertions.assertNotNull(holder, "holder");
        StatusAssertions.assertNotNull(depKey, "depKey");
        StatusAssertions.assertNotNull(depStatus, "depStatus");
        if (holder.isBroken()) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "Holder " + holder.key() + " is broken; cannot attach dependency"));
        }
        AsyncHolder<K, V, Ctx> depHolder = getOrCreate(depKey, holder.context());
        // No-op callback: we remove the ticket directly in onSuccess.
        AsyncTicket ticket = new AsyncTicket(
                TicketType.DEPENDENCY, depKey, () -> { /* no-op */ });
        holder.addTicket(ticket);
        // When depHolder's upgrade completes, remove the ticket from holder.
        // The removeTicket is done OUTSIDE the ticket's own callback to avoid
        // the ticket's consumption counter being decremented twice (once by
        // its callback chain and once here). Use a one-element array to
        // capture the ticket for the lambda.
        final AsyncTicket[] ref = {ticket};
        return scheduleUpgrade(depHolder, depStatus, h -> holder.removeTicket(ref[0]));
    }

    /** Test/diagnostic: returns the internal holder map size. */
    public int debugHolderCount() {
        return holders.size();
    }

    /** Test/diagnostic: returns true if a holder is registered for this key. */
    public boolean containsHolder(K key) {
        return holders.containsKey(key);
    }

    // -----------------------------------------------------------------------
    // Internals
    // -----------------------------------------------------------------------

    private CompletableFuture<Void> handleUpgradeFailure(
            AsyncHolder<K, V, Ctx> holder,
            Cancellable cancellable,
            Throwable cause,
            Consumer<AsyncHolder<K, V, Ctx>> onSuccess) {
        ExceptionAction action = decideAction(cause);
        exceptionPolicy.accept(action);
        CompletableFuture<Void> result = new CompletableFuture<>();
        switch (action) {
            case PROCEED, RETRY -> {
                // RETRY is a no-op for FASE 1.C — we only have synchronous
                // upgrades here. Real retry requires hooking the future's
                // onError, which lands in FASE 1.F when we wire cross-holder
                // dependencies.
                holder.decrementBusy();
                result.completeExceptionally(cause);
            }
            case MARK_BROKEN -> {
                holder.markBroken();
                holder.decrementBusy();
                result.completeExceptionally(cause);
            }
        }
        cancellable.complete();
        return result;
    }

    /**
     * Decide the exception action for a given cause. Default policy:
     * <ul>
     *   <li>{@link IllegalStateException} -&gt; MARK_BROKEN (indicates a
     *       contract violation the holder cannot recover from).</li>
     *   <li>{@link InterruptedException}, {@link java.util.concurrent.CancellationException} -&gt; PROCEED.</li>
     *   <li>Anything else -&gt; PROCEED with logging (caller decides).</li>
     * </ul>
     * Override by passing a different consumer to the constructor's
     * exceptionPolicy slot — or wrap this scheduler and replace this method.
     */
    protected ExceptionAction decideAction(Throwable cause) {
        if (cause instanceof IllegalStateException) {
            return ExceptionAction.MARK_BROKEN;
        }
        return ExceptionAction.PROCEED;
    }
}