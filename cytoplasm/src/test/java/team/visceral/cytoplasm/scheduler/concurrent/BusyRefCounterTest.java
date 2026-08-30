// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.concurrent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

@DisplayName("BusyRefCounter")
class BusyRefCounterTest {

    @Test
    @DisplayName("idle counter reports not busy")
    void idle() {
        BusyRefCounter c = new BusyRefCounter();
        assertFalse(c.isBusy());
    }

    @Test
    @DisplayName("incrementRefCount makes counter busy")
    void incrementBusy() {
        BusyRefCounter c = new BusyRefCounter();
        c.incrementRefCount();
        assertTrue(c.isBusy());
        c.decrementRefCount();
        assertFalse(c.isBusy());
    }

    @Test
    @DisplayName("listener registered while idle fires immediately")
    void listenerIdleFiresNow() {
        BusyRefCounter c = new BusyRefCounter();
        AtomicInteger fired = new AtomicInteger();
        c.addListener(fired::incrementAndGet);
        assertEquals(1, fired.get());
    }

    @Test
    @DisplayName("listener registered while busy fires on decrement-to-zero")
    void listenerBusyFiresOnZero() {
        BusyRefCounter c = new BusyRefCounter();
        c.incrementRefCount();
        AtomicInteger fired = new AtomicInteger();
        c.addListener(fired::incrementAndGet);
        assertEquals(0, fired.get());
        c.decrementRefCount();
        assertEquals(1, fired.get());
    }

    @Test
    @DisplayName("addListenerOnce fires exactly once even with multiple zero transitions")
    void listenerOnce() {
        BusyRefCounter c = new BusyRefCounter();
        AtomicInteger fired = new AtomicInteger();
        c.addListenerOnce(fired::incrementAndGet);
        // Counter is idle; listener should have fired already.
        assertEquals(1, fired.get());
        // Subsequent transitions: listener is consumed, nothing fires.
        c.incrementRefCount();
        c.decrementRefCount();
        c.incrementRefCount();
        c.decrementRefCount();
        assertEquals(1, fired.get());
    }

    @Test
    @DisplayName("decrement below zero throws AssertionError")
    void underflowThrows() {
        BusyRefCounter c = new BusyRefCounter();
        try {
            c.decrementRefCount();
            fail("expected AssertionError");
        } catch (AssertionError expected) {
            assertNotNull(expected.getMessage());
        }
    }

    @Test
    @DisplayName("100 concurrent decrement / increment never loses a listener")
    void concurrentDecrement() throws InterruptedException {
        final int threads = 16;
        final int perThread = 1000;
        BusyRefCounter c = new BusyRefCounter();
        AtomicInteger fired = new AtomicInteger();
        List<Throwable> errors = new ArrayList<>();

        // Pre-increment so we're definitely busy.
        c.incrementRefCount();
        c.addListener(fired::incrementAndGet);

        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        // Each thread: increment then decrement — net zero, but causes
        // transient bumps. Listener should fire exactly ONCE when we finally
        // land at zero at the end.
        for (int t = 0; t < threads; t++) {
            new Thread(() -> {
                ready.countDown();
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        c.incrementRefCount();
                        c.decrementRefCount();
                    }
                } catch (Throwable e) {
                    synchronized (errors) {
                        errors.add(e);
                    }
                } finally {
                    done.countDown();
                }
            }, "worker-" + t).start();
        }

        ready.await();
        start.countDown();
        done.await();

        // Final decrement to reach zero — fires the listener.
        c.decrementRefCount();
        assertEquals(1, fired.get(), "listener must fire exactly once");
        assertTrue(errors.isEmpty(), "no errors: " + errors);
        assertFalse(c.isBusy());
    }

    @Test
    @DisplayName("listener that throws does not propagate")
    void listenerThrows() {
        BusyRefCounter c = new BusyRefCounter();
        c.incrementRefCount();
        c.addListener(() -> {
            throw new RuntimeException("boom");
        });
        // Should not throw — caught internally.
        c.decrementRefCount();
    }
}