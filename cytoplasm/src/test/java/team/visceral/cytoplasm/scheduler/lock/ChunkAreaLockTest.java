// [DELTA] Organellium (2026-09-18) - Module: cytoplasm - ADR 0006 paso 1.2b-2a
package team.visceral.cytoplasm.scheduler.lock;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ADR 0006 paso 1.2b-2a — contrato de {@link ChunkAreaLock}.
 */
class ChunkAreaLockTest {

    @Test
    void nonOverlappingRunImmediately() {
        ChunkAreaLock lock = new ChunkAreaLock();
        AtomicInteger ran = new AtomicInteger();
        lock.submit(new long[]{0}, () -> {
            ran.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        });
        lock.submit(new long[]{1}, () -> {
            ran.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        });
        assertEquals(2, ran.get());
        assertEquals(0, lock.waiterCount());
    }

    @Test
    void overlappingWaitsUntilRelease() {
        ChunkAreaLock lock = new ChunkAreaLock();
        CompletableFuture<Void> firstWork = new CompletableFuture<>();
        AtomicInteger ran = new AtomicInteger();
        lock.submit(new long[]{0, 1}, () -> {
            ran.incrementAndGet();
            return firstWork;
        });
        CompletableFuture<Void> f2 = lock.submit(new long[]{1}, () -> {
            ran.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        });

        assertEquals(1, ran.get(), "el segundo espera (solapa en pos 1)");
        assertEquals(1, lock.waiterCount());
        assertFalse(f2.isDone());

        firstWork.complete(null);

        assertEquals(2, ran.get(), "al liberar corre el segundo");
        assertTrue(f2.isDone());
        assertEquals(0, lock.waiterCount());
    }

    @Test
    void nonOverlappingWhileHeldRunInParallel() {
        ChunkAreaLock lock = new ChunkAreaLock();
        CompletableFuture<Void> firstWork = new CompletableFuture<>();
        AtomicInteger ran = new AtomicInteger();
        lock.submit(new long[]{0}, () -> {
            ran.incrementAndGet();
            return firstWork;
        });
        lock.submit(new long[]{5}, () -> {
            ran.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        });
        assertEquals(2, ran.get(), "no solapan -> corre aun con el primero en vuelo");
        assertEquals(0, lock.waiterCount());
    }

    @Test
    void failureReleasesLocks() {
        ChunkAreaLock lock = new ChunkAreaLock();
        CompletableFuture<Void> failing = new CompletableFuture<>();
        AtomicInteger ran = new AtomicInteger();
        CompletableFuture<Void> f1 = lock.submit(new long[]{0}, () -> {
            ran.incrementAndGet();
            return failing;
        });
        lock.submit(new long[]{0}, () -> {
            ran.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        });
        assertEquals(1, ran.get());

        failing.completeExceptionally(new RuntimeException("boom"));

        assertTrue(f1.isCompletedExceptionally());
        assertEquals(2, ran.get(), "al fallar libera y corre el siguiente");
    }

    @Test
    void atomicAcquireNoPartialDeadlock() {
        // Dos areas solapadas: solo una corre; la otra espera sin tomar locks parciales.
        ChunkAreaLock lock = new ChunkAreaLock();
        CompletableFuture<Void> aWork = new CompletableFuture<>();
        AtomicInteger ran = new AtomicInteger();
        lock.submit(new long[]{10, 11, 12}, () -> {
            ran.incrementAndGet();
            return aWork;
        });
        lock.submit(new long[]{11, 12, 13}, () -> {
            ran.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        });
        assertEquals(1, ran.get());
        assertEquals(1, lock.waiterCount());
        aWork.complete(null);
        assertEquals(2, ran.get());
    }
}
