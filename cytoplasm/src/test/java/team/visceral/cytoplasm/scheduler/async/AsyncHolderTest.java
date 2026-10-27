// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.async;

import team.visceral.cytoplasm.scheduler.ticket.AsyncTicket;
import team.visceral.cytoplasm.scheduler.ticket.TicketType;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("AsyncHolder")
class AsyncHolderTest {

    private AsyncHolder<String, Integer, Object> holder;

    @BeforeEach
    void setUp() {
        holder = new AsyncHolder<>("chunk-1", null);
    }

    @Test
    @DisplayName("starts in INITIAL status with empty ticket list")
    void initialState() {
        assertNotNull(holder);
        assertEquals("chunk-1", holder.key());
        assertEquals(0, holder.ticketCount());
        assertTrue(holder.ticketsSatisfied());
        assertFalse(holder.isBroken());
    }

    @Test
    @DisplayName("addTicket returns true for new, false for duplicate (type, source)")
    void addTicketDedup() {
        AtomicInteger calls = new AtomicInteger();
        Runnable cb = calls::incrementAndGet;
        AsyncTicket t1 = new AsyncTicket(TicketType.DEPENDENCY, "biomes", cb);
        AsyncTicket t2 = new AsyncTicket(TicketType.DEPENDENCY, "biomes", cb);

        assertTrue(holder.addTicket(t1));
        assertFalse(holder.addTicket(t2), "duplicate (type, source) must not be re-added");
        assertEquals(1, holder.ticketCount());
    }

    @Test
    @DisplayName("different sources for same type are distinct tickets")
    void distinctSources() {
        holder.addTicket(new AsyncTicket(TicketType.DEPENDENCY, "biomes-1", () -> {}));
        holder.addTicket(new AsyncTicket(TicketType.DEPENDENCY, "biomes-2", () -> {}));
        holder.addTicket(new AsyncTicket(TicketType.DEPENDENCY, "biomes-3", () -> {}));
        assertEquals(3, holder.ticketCount());
    }

    @Test
    @DisplayName("compareAndSetStatus succeeds once and fails on subsequent mismatched CAS")
    void compareAndSet() {
        AsyncStatus<Object> next = makeStatus("NEXT");
        // First CAS: INITIAL -> NEXT succeeds.
        assertTrue(holder.compareAndSetStatus(AsyncHolder.INITIAL, next, 42));
        assertEquals(42, holder.value());
        assertEquals(next, holder.currentStatus());

        // Second CAS with stale expected fails.
        assertFalse(holder.compareAndSetStatus(AsyncHolder.INITIAL, next, 99));
    }

    @Test
    @DisplayName("markBroken prevents further CAS and clears tickets")
    void markBroken() {
        holder.addTicket(new AsyncTicket(TicketType.DEPENDENCY, "x", () -> {}));
        assertEquals(1, holder.ticketCount());

        holder.markBroken();
        assertTrue(holder.isBroken());
        assertEquals(0, holder.ticketCount());

        AsyncStatus<Object> next = makeStatus("NEXT");
        assertFalse(holder.compareAndSetStatus(AsyncHolder.INITIAL, next, 1));
    }

    @Test
    @DisplayName("busyRef tracks in-flight work")
    void busyRef() {
        // A fresh holder is idle (no work in flight).
        assertTrue(holder.isIdle(), "fresh holder should be idle");
        holder.incrementBusy();
        assertFalse(holder.isIdle());
        holder.incrementBusy();
        assertFalse(holder.isIdle());
        holder.decrementBusy();
        assertFalse(holder.isIdle());
        holder.decrementBusy();
        assertTrue(holder.isIdle());
    }

    @Test
    @DisplayName("onIdle listener fires immediately if already idle")
    void onIdleImmediate() {
        // Constructor leaves holder at busyRef=0, so it's already idle.
        AtomicInteger fired = new AtomicInteger();
        holder.onIdle(fired::incrementAndGet);
        assertEquals(1, fired.get());
    }

    @Test
    @DisplayName("onIdle listener fires after decrement to zero")
    void onIdleDeferred() {
        holder.incrementBusy();
        AtomicInteger fired = new AtomicInteger();
        holder.onIdle(fired::incrementAndGet);
        assertEquals(0, fired.get());
        holder.decrementBusy();
        assertEquals(1, fired.get());
    }

    private static AsyncStatus<Object> makeStatus(String name) {
        return new AsyncStatus<>() {
            @Override
            public String name() { return name; }

            @Override
            public java.util.concurrent.CompletableFuture<Void> upgrade(Object ctx, team.visceral.cytoplasm.scheduler.util.Cancellable cancellable) {
                return java.util.concurrent.CompletableFuture.completedFuture(null);
            }

            @Override
            public TicketType ticketTypeForDependencies() { return TicketType.DEPENDENCY; }
        };
    }
}