// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.async;

import team.visceral.cytoplasm.scheduler.concurrent.BusyRefCounter;
import team.visceral.cytoplasm.scheduler.ticket.AsyncTicket;
import team.visceral.cytoplasm.scheduler.ticket.TicketType;
import team.visceral.cytoplasm.scheduler.util.StatusAssertions;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Per-key state holder for the FASE 1.C async scheduler.
 *
 * <p>An {@code AsyncHolder} represents one item (e.g. one chunk's progress
 * through chunk status phases). It carries:</p>
 * <ul>
 *   <li>A stable identity {@link #key()}.</li>
 *   <li>An opaque {@code value} updated by each status transition.</li>
 *   <li>A current {@link AsyncStatus} (initially {@link #INITIAL}).</li>
 *   <li>A list of pending {@link AsyncTicket}s — dependencies that must
 *       be consumed before the next upgrade can run.</li>
 *   <li>A {@link BusyRefCounter} tracking in-flight work — the scheduler
 *       uses it to know when the holder is safe to remove.</li>
 *   <li>An optional {@code Cancellable} for the currently-running upgrade.</li>
 * </ul>
 *
 * <p>Inspired by FlowSched's {@code ItemHolder} but with no RxJava, no
 * generic {@code ItemStatus} enum-like interface, and no nested {@code KeyStatusPair}.
 * State transitions are explicit method calls.</p>
 *
 * <p>Thread-safe: {@code currentStatus}, {@code value}, and {@code tickets}
 * use atomic/volatile fields. The holder itself is immutable in shape (no
 * external code calls {@code upgrade()}; the {@link AsyncScheduler} does).
 * Concurrent {@link #compareAndSetStatus} calls are race-safe — only the
 * first one wins.</p>
 */
public class AsyncHolder<K, V, Ctx> {

    /**
     * Sentinel initial status — no work has been scheduled yet. Holders are
     * created in this state.
     */
    public static final AsyncStatus<Object> INITIAL = new AsyncStatus<>() {
        @Override
        public String name() {
            return "INITIAL";
        }

        @Override
        public CompletableFuture<Void> upgrade(Object ctx, team.visceral.cytoplasm.scheduler.util.Cancellable cancellable) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public TicketType ticketTypeForDependencies() {
            return TicketType.DEPENDENCY;
        }
    };

    private final K key;
    private final Ctx context;
    private final BusyRefCounter busyRef = new BusyRefCounter();
    private final List<AsyncTicket> tickets = new ArrayList<>();
    private final ConcurrentHashMap<AsyncTicket, Boolean> ticketIndex = new ConcurrentHashMap<>();
    private final AtomicReference<AsyncStatus<Ctx>> currentStatus = new AtomicReference<>();
    private volatile V value;
    private volatile boolean broken;

    public AsyncHolder(K key, Ctx context) {
        this.key = Objects.requireNonNull(key);
        this.context = context; // may be null for tests
        @SuppressWarnings({"unchecked", "rawtypes"})
        AsyncStatus<Ctx> initial = (AsyncStatus) INITIAL;
        this.currentStatus.set(initial);
    }

    public K key() {
        return key;
    }

    public Ctx context() {
        return context;
    }

    public AsyncStatus<Ctx> currentStatus() {
        return currentStatus.get();
    }

    public V value() {
        return value;
    }

    /** True after {@link #markBroken()} — no further transitions allowed. */
    public boolean isBroken() {
        return broken;
    }

    /**
     * Atomically updates {@code currentStatus} and {@code value} if and
     * only if the holder is currently in the expected status. Returns
     * true if the transition succeeded.
     *
     * <p>Used by the scheduler to advance the holder through status phases
     * exactly once per phase. Concurrent {@code upgrade} calls for the
     * same status all lose except the first.</p>
     */
    public boolean compareAndSetStatus(AsyncStatus<Ctx> expected, AsyncStatus<Ctx> next, V newValue) {
        if (broken) {
            return false;
        }
        if (currentStatus.compareAndSet(expected, next)) {
            this.value = newValue;
            return true;
        }
        return false;
    }

    /** Sets the holder's value directly (without status transition). */
    public void setValue(V value) {
        this.value = value;
    }

    /**
     * Adds a ticket. Returns true if it was new, false if a ticket with
     * the same (type, source) was already registered (de-duplication).
     */
    public boolean addTicket(AsyncTicket ticket) {
        synchronized (tickets) {
            // Linear scan — ticket lists are short (typically <8 per holder).
            for (AsyncTicket t : tickets) {
                if (t.type() == ticket.type() && t.source().equals(ticket.source())) {
                    return false;
                }
            }
            tickets.add(ticket);
            ticketIndex.put(ticket, Boolean.TRUE);
            return true;
        }
    }

    /** Number of currently-pending tickets. */
    public int ticketCount() {
        return ticketIndex.size();
    }

    /**
     * Removes a ticket from the pending list (after it fired). Idempotent
     * — removing a non-existent ticket is a no-op.
     */
    public void removeTicket(AsyncTicket ticket) {
        synchronized (tickets) {
            tickets.remove(ticket);
            ticketIndex.remove(ticket);
        }
    }

    /** Snapshot of pending tickets (for tests and metrics). */
    public List<AsyncTicket> ticketsSnapshot() {
        synchronized (tickets) {
            return new ArrayList<>(tickets);
        }
    }

    /** True when no tickets are pending. */
    public boolean ticketsSatisfied() {
        return ticketCount() == 0;
    }

    /**
     * Marks the holder as permanently broken. No further status transitions
     * will succeed. Pending tickets are dropped (their callbacks never fire).
     */
    public void markBroken() {
        this.broken = true;
        synchronized (tickets) {
            tickets.clear();
            ticketIndex.clear();
        }
    }

    /**
     * Returns true when no in-flight work is outstanding. Used by the
     * scheduler to know when the holder can be safely removed from its
     * {@code StampedHashMap}.
     */
    public boolean isIdle() {
        return !busyRef.isBusy();
    }

    /** Increments the in-flight ref count. Call when starting work. */
    public void incrementBusy() {
        busyRef.incrementRefCount();
    }

    /** Decrements the in-flight ref count. Fires listeners when it hits zero. */
    public void decrementBusy() {
        busyRef.decrementRefCount();
    }

    /**
     * Registers a one-shot listener fired the next time {@link #isIdle()}
     * becomes true. If already idle, the listener runs immediately.
     */
    public void onIdle(Runnable listener) {
        busyRef.addListener(listener);
    }

    @Override
    public String toString() {
        return "AsyncHolder{key=" + key
                + ", status=" + statusName(currentStatus.get())
                + ", tickets=" + ticketCount()
                + ", broken=" + broken
                + "}";
    }

    // Stub method to satisfy toString — kept out of the main API surface.
    private static String statusName(AsyncStatus<?> s) {
        return s != null ? s.name() : "null";
    }
}