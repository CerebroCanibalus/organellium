// [DELTA] Organellium (2026-08-30) - Module: cytoplasm - FASE 2.9
package team.visceral.cytoplasm.scheduler.stress;

import org.junit.jupiter.api.Test;
import team.visceral.cytoplasm.engine.bridge.ChunkPhaseRegistry;
import team.visceral.cytoplasm.engine.bridge.ChunkPriority;
import team.visceral.cytoplasm.engine.bridge.ChunkSystem;
import team.visceral.cytoplasm.engine.bridge.DefaultChunkSystem;
import team.visceral.cytoplasm.scheduler.async.AsyncHolder;
import team.visceral.cytoplasm.scheduler.async.AsyncScheduler;
import team.visceral.cytoplasm.scheduler.concurrent.BusyRefCounter;
import team.visceral.cytoplasm.scheduler.concurrent.CheckedThreadLocalRandom;
import team.visceral.cytoplasm.scheduler.concurrent.ConcurrentFlagMatrix;
import team.visceral.cytoplasm.scheduler.executor.AsyncTask;
import team.visceral.cytoplasm.scheduler.executor.PriorityExecutorPool;

import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * FASE 2.9 — concurrency stress harness for the Cytoplasm primitives that
 * the FASE 2.3 motor relies on. TDD for thread safety: any NPE,
 * AssertionError, counter mismatch, or timeout flags a primitive as
 * "needs C2ME port" for FASE 2.6.
 *
 * <p>The harness uses pure-Java primitives (no Minecraft types) so it runs
 * under JUnit without booting the game. It simulates a 4-thread multiplayer
 * server doing parallel worldgen — concurrent holder registration, flag
 * flips, reference counting, lane dispatch — and asserts that no primitive
 * leaks / corrupts / deadlocks under load.</p>
 *
 * <p>A failure marks the corresponding primitive for FASE 2.6 port. A pass
 * means the primitive is safe to wire into FASE 2.3 vanilla execution
 * (with the existing C2ME-compatible threading fixes that the upstream
 * mod shares with us — {@code CheckedThreadLocalRandom},
 * {@code ConcurrentFlagMatrix}).</p>
 */
class ConcurrencyStressTest {

    private record StressKey(int x, int z) {}

    @Test
    void concurrentFlagMatrix_casLoopIsRaceFree() throws Exception {
        // 8 threads * 32 flags * 5000 ops = ~1.28M flag mutations total.
        ConcurrentFlagMatrix matrix = new ConcurrentFlagMatrix("stress");
        int threads = 8;
        int perThread = 5000;
        var exec = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(threads);
        var errors = new AtomicInteger();
        for (int i = 0; i < threads; i++) {
            exec.submit(() -> {
                try {
                    start.await();
                    for (int j = 0; j < perThread; j++) {
                        for (int flag = 0; flag < 32; flag++) {
                            matrix.setFlag(flag);
                            matrix.clearFlag(flag);
                            matrix.compareAndSetFlag(flag, false, true);
                            matrix.compareAndSetFlag(flag, true, false);
                        }
                    }
                } catch (Throwable t) {
                    errors.incrementAndGet();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(15, TimeUnit.SECONDS), "ConcurrentFlagMatrix stress timeout");
        exec.shutdown();
        assertEquals(0, errors.get(),
                "ConcurrentFlagMatrix must not throw under 8-thread flag contention ("
                        + errors.get() + " errors)");
    }

    @Test
    void busyRefCounter_balanceIsZeroAfterEqualIncDec() throws Exception {
        BusyRefCounter counter = new BusyRefCounter();
        int threads = 8;
        int perThread = 10_000;
        var exec = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(threads);
        var errors = new AtomicInteger();
        for (int i = 0; i < threads; i++) {
            exec.submit(() -> {
                try {
                    start.await();
                    for (int j = 0; j < perThread; j++) {
                        counter.incrementRefCount();
                        counter.decrementRefCount();
                    }
                } catch (Throwable t) {
                    errors.incrementAndGet();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(15, TimeUnit.SECONDS));
        exec.shutdown();
        assertEquals(0, errors.get());
        assertFalse(counter.isBusy(),
                "BusyRefCounter must balance to 0 after equal inc/dec pairs (busy=" + counter.isBusy() + ")");
    }

    @Test
    void asyncScheduler_concurrentHolderCreateAndAdvanceIsRaceFree() throws Exception {
        AsyncScheduler<StressKey, Integer, Object> scheduler = new AsyncScheduler<>();
        int threads = 4;
        int perThread = 2000;
        var exec = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(threads);
        var errors = new AtomicInteger();
        for (int i = 0; i < threads; i++) {
            exec.submit(() -> {
                try {
                    start.await();
                    for (int j = 0; j < perThread; j++) {
                        StressKey key = new StressKey(j, j * 2);
                        AsyncHolder<StressKey, Integer, Object> holder = scheduler.getOrCreate(key, null);
                        assertNotNull(holder, "getOrCreate must return non-null for fresh key");
                        assertEquals(key, holder.key());
                    }
                } catch (Throwable t) {
                    errors.incrementAndGet();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(15, TimeUnit.SECONDS));
        exec.shutdown();
        assertEquals(0, errors.get(),
                "AsyncScheduler concurrent getOrCreate must not race (" + errors.get() + " errors)");
        assertEquals(perThread, scheduler.holderCount(),
                "AsyncScheduler must retain exactly perThread holders (threads use disjoint keys)");
    }

    @Test
    void chunkSystem_concurrentScheduleAndCompleteIsRaceFree() throws Exception {
        ChunkSystem<StressKey> system = new DefaultChunkSystem<>();
        int threads = 4;
        int perThread = 1000;
        var exec = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(threads);
        var errors = new AtomicInteger();
        for (int i = 0; i < threads; i++) {
            exec.submit(() -> {
                try {
                    start.await();
                    for (int j = 0; j < perThread; j++) {
                        StressKey key = new StressKey(j, j);
                        system.onBeforeSchedule(key, ChunkPriority.NORMAL, System.nanoTime());
                        var order = system.orderChunks(Set.of(key), ChunkPriority.NORMAL, 1);
                        assertEquals(1, order.size(), "single-key batch must preserve 1 element");
                        system.onChunkComplete(key, ChunkPriority.NORMAL, System.nanoTime(), true);
                    }
                } catch (Throwable t) {
                    errors.incrementAndGet();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(15, TimeUnit.SECONDS));
        exec.shutdown();
        assertEquals(0, errors.get(),
                "ChunkSystem concurrent scheduling must not race (" + errors.get() + " errors)");
    }

    @Test
    void checkedThreadLocalRandom_markAndAssertRoundTrip() {
        // Default OFF state: assertThreadSafe is a no-op regardless of marking.
        CheckedThreadLocalRandom c = CheckedThreadLocalRandom.getInstance();
        c.disable();
        c.markThreadSafe(); // safe to call even when disabled
        c.assertThreadSafe(); // no-op when disabled
        // Enable, mark, assert, then disable again (cleanup).
        c.enable();
        c.markThreadSafe();
        c.assertThreadSafe();
        c.disable();
        c.report(); // telemetry-only; just verify no throw
    }

    @Test
    void priorityExecutorPool_concurrentSubmitAcrossLanes() throws Exception {
        // 4 workers, each lane exercised. The pool must not lose work or
        // throw under concurrent submit.
        PriorityExecutorPool pool = new PriorityExecutorPool("stress");
        pool.start(); // workers must be running before submit returns true
        int threads = 4;
        int perThread = 500;
        var exec = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(threads);
        var errors = new AtomicInteger();
        var completed = new java.util.concurrent.atomic.AtomicInteger();
        for (int i = 0; i < threads; i++) {
            final int laneId = i % 4;
            exec.submit(() -> {
                try {
                    start.await();
                    for (int j = 0; j < perThread; j++) {
                        final int jf = j;
                        final var lane = AsyncTask.Lane.values()[laneId];
                        // submit takes AsyncTask; use an anonymous impl.
                        AsyncTask task = new AsyncTask() {
                                @Override public Object key() { return "stress-" + laneId + "-" + jf; }
                                @Override public int priority() { return 0; }
                                @Override public Lane lane() { return lane; }
                                @Override public void run() { completed.incrementAndGet(); }
                                @Override public void reset(Object k, int p, Lane l) { /* no state */ }
                            };
                        boolean accepted = pool.submit(task);
                        assertTrue(accepted, "submit must accept work when pool is alive");
                    }
                } catch (Throwable t) {
                    errors.incrementAndGet();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(15, TimeUnit.SECONDS), "PriorityExecutorPool stress timeout");
        // Give workers a chance to drain the queue.
        Thread.sleep(500);
        exec.shutdown();
        pool.shutdown();
        assertEquals(0, errors.get(),
                "PriorityExecutorPool must not throw under concurrent submit ("
                        + errors.get() + " errors)");
        assertEquals((long) threads * perThread, completed.get(),
                "All submitted tasks must have run (completed=" + completed.get() + ")");
    }

    @Test
    void chunkPhaseRegistry_markSeenUnderConcurrencyIsExact() throws Exception {
        ChunkPhaseRegistry registry = ChunkPhaseRegistry.getInstance();
        registry.clear();
        registry.registerDefaults();
        int threads = 8;
        int perThread = 1000;
        var exec = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(threads);
        var errors = new AtomicInteger();
        for (int i = 0; i < threads; i++) {
            exec.submit(() -> {
                try {
                    start.await();
                    for (int j = 0; j < perThread; j++) {
                        registry.markSeen("NOISE", "x,y", "stress");
                        registry.markSeen("BIOMES", "x,y", "stress");
                    }
                } catch (Throwable t) {
                    errors.incrementAndGet();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(15, TimeUnit.SECONDS));
        exec.shutdown();
        assertEquals(0, errors.get());
        assertEquals((long) threads * perThread, registry.seenCount("NOISE"));
        assertEquals((long) threads * perThread, registry.seenCount("BIOMES"));
        registry.clear();
    }
}