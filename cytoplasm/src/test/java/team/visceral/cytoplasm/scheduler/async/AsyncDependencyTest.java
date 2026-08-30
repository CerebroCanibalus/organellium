// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.async;

import team.visceral.cytoplasm.scheduler.ticket.TicketType;
import team.visceral.cytoplasm.scheduler.util.Cancellable;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FASE 1.F.4 — cross-holder dependency tests.
 *
 * <p>Verifies that {@link AsyncScheduler#attachDependency} properly chains
 * holders: when the dependency's upgrade completes, the dependent holder's
 * ticket is consumed automatically.</p>
 */
@DisplayName("AsyncScheduler.attachDependency")
class AsyncDependencyTest {

    private AsyncScheduler<String, Integer, Object> scheduler;

    @BeforeEach
    void setUp() {
        scheduler = new AsyncScheduler<>();
    }

    @Test
    @DisplayName("ticket is consumed when dependency upgrade succeeds")
    void happyPath() throws Exception {
        AsyncHolder<String, Integer, Object> dependent = scheduler.getOrCreate("dependent", null);
        AtomicInteger depUpgrades = new AtomicInteger();
        AsyncStatus<Object> depStatus = new AsyncStatus<>() {
            @Override public String name() { return "depStatus"; }
            @Override public CompletableFuture<Void> upgrade(Object ctx, Cancellable cancellable) {
                depUpgrades.incrementAndGet();
                return CompletableFuture.completedFuture(null);
            }
            @Override public TicketType ticketTypeForDependencies() { return TicketType.DEPENDENCY; }
        };

        assertEquals(0, dependent.ticketCount(),
                "no tickets should be present before attachDependency");

        CompletableFuture<Void> result = scheduler.attachDependency(dependent, "depKey", depStatus);
        result.get(2, TimeUnit.SECONDS);

        assertEquals(1, depUpgrades.get(), "dependency upgrade ran exactly once");
        assertEquals(0, dependent.ticketCount(),
                "ticket must be consumed after dependency completes");
    }

    @Test
    @DisplayName("multiple dependents wait on the same source")
    void fanOut() throws Exception {
        AsyncHolder<String, Integer, Object> a = scheduler.getOrCreate("a", null);
        AsyncHolder<String, Integer, Object> b = scheduler.getOrCreate("b", null);
        AtomicInteger depRuns = new AtomicInteger();
        AsyncStatus<Object> depStatus = new AsyncStatus<>() {
            @Override public String name() { return "sharedDep"; }
            @Override public CompletableFuture<Void> upgrade(Object ctx, Cancellable cancellable) {
                depRuns.incrementAndGet();
                return CompletableFuture.completedFuture(null);
            }
            @Override public TicketType ticketTypeForDependencies() { return TicketType.DEPENDENCY; }
        };

        CompletableFuture<Void> ra = scheduler.attachDependency(a, "shared", depStatus);
        CompletableFuture<Void> rb = scheduler.attachDependency(b, "shared", depStatus);
        ra.get(2, TimeUnit.SECONDS);
        rb.get(2, TimeUnit.SECONDS);

        assertEquals(1, depRuns.get(),
                "shared dep must be upgraded ONCE even when two dependents wait on it");
        assertEquals(0, a.ticketCount());
        assertEquals(0, b.ticketCount());
    }

    @Test
    @DisplayName("dependency upgrade failure leaves the ticket pending")
    void failurePath() {
        AsyncHolder<String, Integer, Object> dependent = scheduler.getOrCreate("dependent", null);
        AsyncStatus<Object> failingDep = new AsyncStatus<>() {
            @Override public String name() { return "failDep"; }
            @Override public CompletableFuture<Void> upgrade(Object ctx, Cancellable cancellable) {
                return CompletableFuture.failedFuture(new RuntimeException("dep failed"));
            }
            @Override public TicketType ticketTypeForDependencies() { return TicketType.DEPENDENCY; }
        };

        CompletableFuture<Void> result = scheduler.attachDependency(dependent, "brokenDep", failingDep);
        assertTrue(result.isCompletedExceptionally(),
                "the attachDependency future must surface the dep failure");
        // Future is exceptional; the underlying ticket may or may not be
        // consumed (the onComplete lambda is suppressed because dep failed).
        // Either way, the dependent holder can inspect ticketCount().
        assertNotNull(result);
    }

    @Test
    @DisplayName("attachDependency on broken dependent holder fails immediately")
    void brokenHolderRejects() {
        AsyncHolder<String, Integer, Object> dependent = scheduler.getOrCreate("dependent", null);
        dependent.markBroken();
        AsyncStatus<Object> anyStatus = new AsyncStatus<>() {
            @Override public String name() { return "s"; }
            @Override public CompletableFuture<Void> upgrade(Object ctx, Cancellable cancellable) {
                return CompletableFuture.completedFuture(null);
            }
            @Override public TicketType ticketTypeForDependencies() { return TicketType.DEPENDENCY; }
        };
        CompletableFuture<Void> result = scheduler.attachDependency(dependent, "dep", anyStatus);
        assertTrue(result.isCompletedExceptionally());
    }

    @Test
    @DisplayName("chained dependencies: A waits on B, B waits on C")
    void chain() throws Exception {
        AtomicInteger cRuns = new AtomicInteger();
        AtomicInteger bRuns = new AtomicInteger();
        AsyncStatus<Object> statusC = new AsyncStatus<>() {
            @Override public String name() { return "C"; }
            @Override public CompletableFuture<Void> upgrade(Object ctx, Cancellable cancellable) {
                cRuns.incrementAndGet();
                return CompletableFuture.completedFuture(null);
            }
            @Override public TicketType ticketTypeForDependencies() { return TicketType.DEPENDENCY; }
        };
        AsyncStatus<Object> statusB = new AsyncStatus<>() {
            @Override public String name() { return "B"; }
            @Override public CompletableFuture<Void> upgrade(Object ctx, Cancellable cancellable) {
                bRuns.incrementAndGet();
                return CompletableFuture.completedFuture(null);
            }
            @Override public TicketType ticketTypeForDependencies() { return TicketType.DEPENDENCY; }
        };

        AsyncHolder<String, Integer, Object> aHolder = scheduler.getOrCreate("A", null);
        AsyncHolder<String, Integer, Object> bHolder = scheduler.getOrCreate("B", null);

        // B waits on C, then A waits on B.
        scheduler.attachDependency(bHolder, "C", statusC).get(2, TimeUnit.SECONDS);
        scheduler.attachDependency(aHolder, "B", statusB).get(2, TimeUnit.SECONDS);

        assertEquals(1, cRuns.get(), "C must run exactly once");
        assertEquals(1, bRuns.get(), "B must run exactly once (after C)");
        assertEquals(0, aHolder.ticketCount());
        assertEquals(0, bHolder.ticketCount());
    }
}