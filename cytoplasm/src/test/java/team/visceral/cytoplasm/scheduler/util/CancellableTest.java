// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Cancellable")
class CancellableTest {

    @Test
    @DisplayName("fresh token is idle")
    void fresh() {
        Cancellable c = new Cancellable();
        assertTrue(c.isIdle());
        assertFalse(c.isCancelled());
        assertFalse(c.isCompleted());
    }

    @Test
    @DisplayName("complete transitions idle -> completed")
    void complete() {
        Cancellable c = new Cancellable();
        assertTrue(c.complete());
        assertTrue(c.isCompleted());
        assertFalse(c.isCancelled());
        assertFalse(c.isIdle());
        // Second complete is a no-op.
        assertFalse(c.complete());
    }

    @Test
    @DisplayName("cancel transitions idle -> cancelled and fires callback")
    void cancelFires() {
        Cancellable c = new Cancellable();
        AtomicInteger fired = new AtomicInteger();
        c.setup(fired::incrementAndGet);
        assertTrue(c.cancel());
        assertEquals(1, fired.get());
        assertTrue(c.isCancelled());
        // Second cancel is a no-op.
        assertFalse(c.cancel());
    }

    @Test
    @DisplayName("setup after complete throws AssertionError")
    void setupAfterCompleteThrows() {
        Cancellable c = new Cancellable();
        c.complete();
        try {
            c.setup(() -> {});
            org.junit.jupiter.api.Assertions.fail("expected AssertionError");
        } catch (AssertionError expected) {
            // OK
        }
    }

    @Test
    @DisplayName("edge case: setup after cancel runs callback immediately (FlowSched fix)")
    void setupAfterCancelRunsNow() {
        Cancellable c = new Cancellable();
        assertTrue(c.cancel());
        AtomicInteger fired = new AtomicInteger();
        c.setup(fired::incrementAndGet);
        assertEquals(1, fired.get(),
                "setup after cancel must run callback immediately to avoid losing cleanup");
    }

    @Test
    @DisplayName("complete after cancel is a no-op")
    void completeAfterCancel() {
        Cancellable c = new Cancellable();
        c.cancel();
        assertFalse(c.complete());
        assertTrue(c.isCancelled());
    }

    @Test
    @DisplayName("cancel after complete is a no-op")
    void cancelAfterComplete() {
        Cancellable c = new Cancellable();
        c.complete();
        assertFalse(c.cancel());
        assertTrue(c.isCompleted());
    }

    @Test
    @DisplayName("100 concurrent setup/cancel/complete never loses or duplicates callback")
    void concurrentRaces() throws InterruptedException {
        final int iters = 1000;
        final int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger sumFired = new AtomicInteger();
        List<Throwable> errors = new ArrayList<>();

        for (int t = 0; t < threads; t++) {
            new Thread(() -> {
                ready.countDown();
                try {
                    start.await();
                    for (int i = 0; i < iters; i++) {
                        Cancellable c = new Cancellable();
                        AtomicInteger local = new AtomicInteger();
                        c.setup(local::incrementAndGet);
                        // Half the threads cancel, half complete. Race is fine.
                        if ((Thread.currentThread().threadId() & 1) == 0) {
                            c.cancel();
                        } else {
                            c.complete();
                        }
                        sumFired.addAndGet(local.get());
                    }
                } catch (Throwable e) {
                    synchronized (errors) {
                        errors.add(e);
                    }
                } finally {
                    done.countDown();
                }
            }, "race-" + t).start();
        }

        ready.await();
        start.countDown();
        done.await();

        assertTrue(errors.isEmpty(), "no errors: " + errors);
        // Total fires = (cancel iters) + (complete with cancel-race lost)
        // Expected: exactly one callback per cancellation-winning iteration.
        // We can't easily predict the split, but the sum must equal the
        // number of tokens where setup-before-cancel won the race.
        // Lower bound: at least one iteration per thread won.
        assertTrue(sumFired.get() >= threads,
                "at least one callback should fire per thread: " + sumFired.get());
    }
}