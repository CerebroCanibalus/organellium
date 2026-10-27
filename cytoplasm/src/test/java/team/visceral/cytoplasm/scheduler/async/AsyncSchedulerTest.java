// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.async;

import team.visceral.cytoplasm.scheduler.exception.ExceptionAction;
import team.visceral.cytoplasm.scheduler.ticket.AsyncTicket;
import team.visceral.cytoplasm.scheduler.ticket.TicketType;
import team.visceral.cytoplasm.scheduler.util.Cancellable;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("AsyncScheduler")
class AsyncSchedulerTest {

    private AsyncScheduler<String, Integer, Object> scheduler;

    @BeforeEach
    void setUp() {
        scheduler = new AsyncScheduler<>();
    }

    @Test
    @DisplayName("getOrCreate creates a holder and de-duplicates by key")
    void getOrCreate() {
        AsyncHolder<String, Integer, Object> h1 = scheduler.getOrCreate("k1", null);
        assertNotNull(h1);
        assertEquals("k1", h1.key());
        assertEquals(1, scheduler.debugHolderCount());

        // Second call returns the same instance.
        AsyncHolder<String, Integer, Object> h1Again = scheduler.getOrCreate("k1", null);
        assertEquals(h1, h1Again);
        assertEquals(1, scheduler.debugHolderCount());
    }

    @Test
    @DisplayName("scheduleUpgrade runs the upgrade and fires onSuccess")
    void successfulUpgrade() throws Exception {
        AsyncHolder<String, Integer, Object> holder = scheduler.getOrCreate("k1", null);
        AtomicInteger onSuccessCalled = new AtomicInteger();
        CompletableFuture<Void> result = scheduler.scheduleUpgrade(holder, makeStatus("S1"), h -> {
            onSuccessCalled.incrementAndGet();
            assertEquals("S1", h.currentStatus().name());
        });
        // Wait for completion.
        result.get(2, TimeUnit.SECONDS);
        assertEquals(1, onSuccessCalled.get());
        assertEquals("S1", holder.currentStatus().name());
    }

    @Test
    @DisplayName("scheduleUpgrade propagates upgrade failure as exception")
    void failedUpgrade() {
        AsyncHolder<String, Integer, Object> holder = scheduler.getOrCreate("k1", null);
        CompletableFuture<Void> result = scheduler.scheduleUpgrade(holder,
                makeFailingStatus("S1", new RuntimeException("nope")),
                null);
        ExecutionException ex = assertThrows(ExecutionException.class,
                () -> result.get(2, TimeUnit.SECONDS));
        assertNotNull(ex.getCause());
        assertEquals("nope", ex.getCause().getMessage());
        // Holder's busyRef should be back to zero.
        assertTrue(holder.isIdle(), "holder must be idle after failed upgrade");
    }

    @Test
    @DisplayName("IllegalStateException from upgrade marks the holder broken")
    void illegalStateMarksBroken() {
        AsyncHolder<String, Integer, Object> holder = scheduler.getOrCreate("k1", null);
        CompletableFuture<Void> result = scheduler.scheduleUpgrade(holder,
                makeFailingStatus("S1", new IllegalStateException("contract violation")),
                null);
        assertThrows(ExecutionException.class, () -> result.get(2, TimeUnit.SECONDS));
        assertTrue(holder.isBroken(), "IllegalStateException must mark holder broken");
    }

    @Test
    @DisplayName("scheduleUpgrade on broken holder fails")
    void brokenHolderRejects() {
        AsyncHolder<String, Integer, Object> holder = scheduler.getOrCreate("k1", null);
        holder.markBroken();
        CompletableFuture<Void> result = scheduler.scheduleUpgrade(holder, makeStatus("S1"), null);
        assertThrows(ExecutionException.class, () -> result.get(2, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("attachExternalTicket + consumeCallback fires callback")
    void externalTicket() {
        AsyncHolder<String, Integer, Object> holder = scheduler.getOrCreate("k1", null);
        AtomicInteger fired = new AtomicInteger();
        AsyncTicket ticket = scheduler.attachExternalTicket(holder, "external-source", fired::incrementAndGet);
        assertEquals(1, holder.ticketCount());
        ticket.consumeCallback();
        // Ticket is consumed but remains in the list (we don't auto-remove).
        // Scheduler would remove it on the next upgrade; tests just check firing.
        assertEquals(1, fired.get());
    }

    @Test
    @DisplayName("1000 concurrent schedules do not lose a single upgrade")
    void concurrentSchedules() throws InterruptedException {
        final int n = 1000;
        CountDownLatch done = new CountDownLatch(n);
        AtomicInteger errors = new AtomicInteger();
        for (int i = 0; i < n; i++) {
            final int idx = i;
            new Thread(() -> {
                try {
                    AsyncHolder<String, Integer, Object> h = scheduler.getOrCreate("k" + idx, null);
                    CompletableFuture<Void> f = scheduler.scheduleUpgrade(h, makeStatus("S"), null);
                    f.get(5, TimeUnit.SECONDS);
                    done.countDown();
                } catch (Throwable t) {
                    errors.incrementAndGet();
                    done.countDown();
                }
            }, "sched-" + idx).start();
        }
        assertTrue(done.await(30, TimeUnit.SECONDS), "all schedules should complete");
        assertEquals(0, errors.get(), "no errors expected, got: " + errors.get());
        assertEquals(n, scheduler.debugHolderCount());
    }

    @Test
    @DisplayName("exceptionPolicy consumer is invoked with the chosen action")
    void exceptionPolicyInvoked() {
        List<ExceptionAction> seen = new ArrayList<>();
        AsyncScheduler<String, Integer, Object> custom = new AsyncScheduler<>(seen::add);
        AsyncHolder<String, Integer, Object> holder = custom.getOrCreate("k1", null);
        try {
            custom.scheduleUpgrade(holder,
                    makeFailingStatus("S", new RuntimeException("nope")), null).get(2, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
        assertEquals(1, seen.size());
        assertEquals(ExceptionAction.PROCEED, seen.get(0));
    }

    @Test
    @DisplayName("holderCount reflects registered holders")
    void holderCount() {
        assertEquals(0, scheduler.holderCount());
        scheduler.getOrCreate("k1", null);
        assertEquals(1, scheduler.holderCount());
        scheduler.getOrCreate("k2", null);
        scheduler.getOrCreate("k3", null);
        assertEquals(3, scheduler.holderCount());
    }

    @Test
    @DisplayName("remove on idle holder succeeds")
    void removeIdle() {
        AsyncHolder<String, Integer, Object> holder = scheduler.getOrCreate("k1", null);
        assertEquals(1, scheduler.holderCount());
        assertTrue(scheduler.remove("k1"));
        assertEquals(0, scheduler.holderCount());
    }

    @Test
    @DisplayName("remove on busy holder is refused")
    void removeBusyRefused() {
        AsyncHolder<String, Integer, Object> holder = scheduler.getOrCreate("k1", null);
        holder.incrementBusy();
        assertFalse(scheduler.remove("k1"));
        assertEquals(1, scheduler.holderCount());
        holder.decrementBusy();
        assertTrue(scheduler.remove("k1"));
    }

    // Helpers ----------------------------------------------------------------

    private static AsyncStatus<Object> makeStatus(String name) {
        return new AsyncStatus<>() {
            @Override
            public String name() { return name; }

            @Override
            public CompletableFuture<Void> upgrade(Object ctx, Cancellable cancellable) {
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public TicketType ticketTypeForDependencies() { return TicketType.DEPENDENCY; }
        };
    }

    private static AsyncStatus<Object> makeFailingStatus(String name, Throwable cause) {
        return new AsyncStatus<>() {
            @Override
            public String name() { return name; }

            @Override
            public CompletableFuture<Void> upgrade(Object ctx, Cancellable cancellable) {
                return CompletableFuture.failedFuture(cause);
            }

            @Override
            public TicketType ticketTypeForDependencies() { return TicketType.DEPENDENCY; }
        };
    }
}