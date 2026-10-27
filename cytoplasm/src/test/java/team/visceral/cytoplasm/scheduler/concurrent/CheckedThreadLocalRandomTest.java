// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.concurrent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for FASE 2.0 — CheckedThreadLocalRandom (thread-unsafe random detector).
 *
 * <p>Pure JUnit (no Minecraft). Verifies:
 * <ul>
 *   <li>enable/disable toggles detection</li>
 *   <li>disabled path is a no-op (assertions do nothing, counters don't tick)</li>
 *   <li>markThreadSafe / markThreadUnsafe lifecycle</li>
 *   <li>assertThreadSafe throws on unregistered threads</li>
 *   <li>assertThreadSafe passes on registered threads</li>
 *   <li>multi-threaded registration works (no lost updates)</li>
 *   <li>telemetry counters increment correctly</li>
 *   <li>AssertionError contains thread id + hint</li>
 * </ul>
 */
class CheckedThreadLocalRandomTest {

    private CheckedThreadLocalRandom checker;

    @BeforeEach
    void setUp() {
        this.checker = CheckedThreadLocalRandom.getInstance();
        this.checker.clear();
        this.checker.resetCounters();
        this.checker.disable();
    }

    @AfterEach
    void tearDown() {
        this.checker.clear();
        this.checker.resetCounters();
        this.checker.disable();
    }

    @Test
    void singletonIdentity() {
        CheckedThreadLocalRandom a = CheckedThreadLocalRandom.getInstance();
        CheckedThreadLocalRandom b = CheckedThreadLocalRandom.getInstance();
        assertSame(a, b, "getInstance must return the same object");
    }

    @Test
    void disabledByDefault() {
        assertFalse(checker.isEnabled(), "checker starts disabled");
    }

    @Test
    void enableDisableTogglesDetection() {
        checker.enable();
        assertTrue(checker.isEnabled());
        checker.disable();
        assertFalse(checker.isEnabled());
    }

    @Test
    void disabledAssertionIsNoOp() {
        // Current thread is NOT in whitelist, but detection is OFF
        checker.assertThreadSafe();
        assertEquals(0L, checker.assertionCount(),
                "disabled assertion must not increment counter");
    }

    @Test
    void safeThreadListStartsEmpty() {
        assertEquals(0, checker.safeThreadCount());
    }

    @Test
    void markThreadSafeRegistersCurrentThread() {
        long tid = Thread.currentThread().getId();
        checker.markThreadSafe();
        assertEquals(1, checker.safeThreadCount());
        assertTrue(checker.safeThreadCount() > 0);
        assertTrue(checker.isCurrentThreadSafe());
        // sanity: the markThreadSafe overload with explicit id also works
        checker.markThreadSafe(tid + 9999L);
        assertEquals(2, checker.safeThreadCount());
    }

    @Test
    void markThreadUnsafeDeregistersCurrentThread() {
        checker.markThreadSafe();
        assertEquals(1, checker.safeThreadCount());
        checker.markThreadUnsafe();
        assertEquals(0, checker.safeThreadCount());
        assertFalse(checker.isCurrentThreadSafe());
    }

    @Test
    void assertThreadSafePassesForRegisteredThread() {
        checker.enable();
        checker.markThreadSafe();
        // Must NOT throw — current thread is in whitelist
        assertDoesNotThrow(() -> checker.assertThreadSafe());
        assertEquals(1L, checker.assertionCount());
        assertEquals(0L, checker.violationCount());
    }

    @Test
    void assertThreadSafeThrowsForUnregisteredThread() {
        checker.enable();
        // Current thread is NOT in whitelist
        AssertionError err = assertThrows(AssertionError.class,
                () -> checker.assertThreadSafe());
        // Error message must contain thread id + hint
        String msg = err.getMessage();
        assertNotNull(msg);
        assertTrue(msg.contains("Thread-unsafe random access detected"),
                "message must contain violation header");
        assertTrue(msg.contains(String.valueOf(Thread.currentThread().getId())),
                "message must contain thread id");
        assertTrue(msg.contains(Thread.currentThread().getName()),
                "message must contain thread name");
        assertTrue(msg.contains("worldgen-safe"),
                "message must explain the registration requirement");
        assertTrue(msg.contains("Vanilla ThreadLocalRandom"),
                "message must point at the offending vanilla call");
        assertEquals(1L, checker.violationCount(),
                "violation counter must increment exactly once");
    }

    @Test
    void clearRemovesAllRegistrations() {
        checker.markThreadSafe();
        checker.markThreadSafe(123L);
        checker.markThreadSafe(456L);
        assertEquals(3, checker.safeThreadCount());
        checker.clear();
        assertEquals(0, checker.safeThreadCount());
    }

    @Test
    void resetCountersOnlyAffectsTelemetry() {
        checker.enable();
        checker.markThreadSafe();
        checker.assertThreadSafe();
        assertEquals(1L, checker.assertionCount());
        checker.resetCounters();
        assertEquals(0L, checker.assertionCount());
        // Whitelist NOT cleared
        assertTrue(checker.isCurrentThreadSafe());
    }

    @Test
    void multiThreadedRegistrationNoLostUpdates() throws Exception {
        int threads = 16;
        ExecutorService exec = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            exec.submit(() -> {
                try {
                    start.await();
                    CheckedThreadLocalRandom.getInstance().markThreadSafe();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS));
        exec.shutdown();
        assertEquals(threads, checker.safeThreadCount(),
                "no registrations lost under concurrency");
    }

    @Test
    void multiThreadedAssertionsDoNotInterfere() throws Exception {
        checker.enable();
        int threads = 8;
        int perThread = 1000;
        ExecutorService exec = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicReference<Throwable> failureRef = new AtomicReference<>();
        for (int t = 0; t < threads; t++) {
            exec.submit(() -> {
                try {
                    // Each worker thread must register itself before assertions
                    checker.markThreadSafe();
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        checker.assertThreadSafe();
                    }
                } catch (Throwable th) {
                    failureRef.compareAndSet(null, th);
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS));
        exec.shutdown();
        assertNull(failureRef.get(),
                "registered threads must never trip the assertion");
        // Total assertions = workers only (threads * perThread) — main thread
        // does not call it from this test (assertionCount tracks only
        // successful + failed assertions, not registration).
        assertEquals((long) threads * perThread, checker.assertionCount());
        assertEquals(0L, checker.violationCount());
    }

    @Test
    void reportIncludesKeyCounters() {
        checker.enable();
        checker.markThreadSafe();
        checker.assertThreadSafe();
        String report = checker.report();
        assertTrue(report.startsWith("CheckedThreadLocalRandom["));
        assertTrue(report.contains("enabled=true"));
        assertTrue(report.contains("safe=1"));
        assertTrue(report.contains("assertions=1"));
        assertTrue(report.contains("violations=0"));
    }

    @Test
    void assertionErrorMessageIncludesStackHint() {
        checker.enable();
        AssertionError err = assertThrows(AssertionError.class,
                () -> checker.assertThreadSafe());
        String msg = err.getMessage();
        // The assertion must include a "Stack (top 5 frames)" hint pointing
        // at the offending call site (this test method itself, here).
        assertTrue(msg.contains("Stack (top 5 frames)"),
                "message must include a stack hint, was: " + msg);
        // First frame should reference this test class
        assertTrue(msg.contains("CheckedThreadLocalRandomTest"),
                "stack hint should reference the call site");
    }
}