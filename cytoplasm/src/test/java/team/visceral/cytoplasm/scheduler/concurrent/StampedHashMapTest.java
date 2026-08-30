// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.concurrent;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("StampedHashMap")
class StampedHashMapTest {

    private StampedHashMap<String, Integer> map;

    @BeforeEach
    void setUp() {
        map = new StampedHashMap<>();
    }

    @Test
    @DisplayName("put and get round-trip")
    void putGet() {
        assertNull(map.put("a", 1));
        assertEquals(1, map.get("a"));
        assertEquals(1, map.put("a", 2)); // returns previous
        assertEquals(2, map.get("a"));
        assertEquals(1, map.size());
    }

    @Test
    @DisplayName("computeIfAbsent runs only on first insertion")
    void computeIfAbsent() {
        AtomicInteger calls = new AtomicInteger();
        map.computeIfAbsent("k", k -> { calls.incrementAndGet(); return 42; });
        map.computeIfAbsent("k", k -> { calls.incrementAndGet(); return 99; });
        assertEquals(1, calls.get());
        assertEquals(42, map.get("k"));
    }

    @Test
    @DisplayName("computeIfAbsent returns null when function returns null")
    void computeIfAbsentNull() {
        assertNull(map.computeIfAbsent("k", k -> null));
        assertFalse(map.containsKey("k"));
        assertEquals(0, map.size());
    }

    @Test
    @DisplayName("remove returns previous value or null")
    void remove() {
        assertNull(map.remove("absent"));
        map.put("a", 7);
        assertEquals(7, map.remove("a"));
        assertNull(map.remove("a"));
        assertEquals(0, map.size());
    }

    @Test
    @DisplayName("compute removes mapping when function returns null")
    void computeRemove() {
        map.put("a", 5);
        assertNull(map.compute("a", (k, v) -> null));
        assertFalse(map.containsKey("a"));
    }

    @Test
    @DisplayName("compute replaces existing value")
    void computeReplace() {
        map.put("a", 5);
        assertEquals(10, map.compute("a", (k, v) -> v * 2));
        assertEquals(10, map.get("a"));
    }

    @Test
    @DisplayName("100 concurrent puts lose no entries")
    void concurrentPuts() throws InterruptedException {
        final int threads = 16;
        final int perThread = 1000;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        List<Throwable> errors = new ArrayList<>();

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            new Thread(() -> {
                ready.countDown();
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        map.put("t" + tid + "_" + i, i);
                    }
                } catch (Throwable e) {
                    synchronized (errors) {
                        errors.add(e);
                    }
                } finally {
                    done.countDown();
                }
            }, "putter-" + tid).start();
        }

        ready.await();
        start.countDown();
        done.await();

        assertTrue(errors.isEmpty(), "no errors during concurrent puts: " + errors);
        assertEquals(threads * perThread, map.size());
    }

    @Test
    @DisplayName("100 concurrent reads + 1 writer see consistent values")
    void concurrentReadWrite() throws InterruptedException {
        // Seed the map with values 0..99.
        for (int i = 0; i < 100; i++) {
            map.put("k" + i, i);
        }

        final int readers = 16;
        final int iters = 5000;
        final int maxVal = iters + 99; // writer may write up to iters+k for each k
        CountDownLatch ready = new CountDownLatch(readers + 1);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(readers + 1);
        AtomicInteger nullReads = new AtomicInteger();
        AtomicInteger outOfRangeReads = new AtomicInteger();

        // Readers — every value we see must be non-null and within the
        // expected range [k, iters + k]. The exact value depends on how
        // many puts the writer has performed for that key.
        for (int r = 0; r < readers; r++) {
            new Thread(() -> {
                ready.countDown();
                try {
                    start.await();
                    for (int i = 0; i < iters; i++) {
                        for (int k = 0; k < 100; k++) {
                            Integer v = map.get("k" + k);
                            if (v == null) {
                                nullReads.incrementAndGet();
                                continue;
                            }
                            if (v < k || v > maxVal) {
                                outOfRangeReads.incrementAndGet();
                            }
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    done.countDown();
                }
            }, "reader-" + r).start();
        }

        // Writer — bumps values to iters + k by the end.
        new Thread(() -> {
            ready.countDown();
            try {
                start.await();
                for (int i = 0; i < iters; i++) {
                    for (int k = 0; k < 100; k++) {
                        map.put("k" + k, i + k + 1);
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                done.countDown();
            }
        }, "writer").start();

        ready.await();
        start.countDown();
        done.await();

        // No key was ever removed, so null reads would be a bug. Out-of-range
        // reads would mean a torn read (saw bytes from old + new value).
        assertEquals(0, nullReads.get(),
                "key should never be missing — reader saw null");
        assertEquals(0, outOfRangeReads.get(),
                "reader saw value outside expected range [k, iters+k]");
    }

    @Test
    @DisplayName("computeIfAbsent under concurrent contention inserts exactly once")
    void computeIfAbsentConcurrent() throws InterruptedException {
        final int threads = 32;
        final String key = "shared";
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger inserts = new AtomicInteger();
        Set<Integer> observedValues = java.util.Collections.synchronizedSet(new HashSet<>());

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            new Thread(() -> {
                ready.countDown();
                try {
                    start.await();
                    Integer v = map.computeIfAbsent(key, k -> {
                        inserts.incrementAndGet();
                        return tid;
                    });
                    observedValues.add(v);
                } catch (Throwable ignored) {
                } finally {
                    done.countDown();
                }
            }, "cia-" + tid).start();
        }

        ready.await();
        start.countDown();
        done.await();

        // Exactly one thread's mappingFunction runs.
        assertEquals(1, inserts.get(),
                "mappingFunction should run exactly once under concurrent contention");
        // All threads see the same value.
        assertEquals(1, observedValues.size());
    }

    @Test
    @DisplayName("clear empties the map under contention")
    void clear() throws InterruptedException {
        for (int i = 0; i < 1000; i++) {
            map.put("k" + i, i);
        }
        CountDownLatch ready = new CountDownLatch(4);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(4);
        AtomicReference<Integer> maxSize = new AtomicReference<>(0);

        for (int i = 0; i < 3; i++) {
            new Thread(() -> {
                ready.countDown();
                try {
                    start.await();
                    for (int j = 0; j < 100; j++) {
                        int s = map.size();
                        maxSize.updateAndGet(prev -> Math.max(prev, s));
                    }
                } catch (Throwable ignored) {
                } finally {
                    done.countDown();
                }
            }, "reader-" + i).start();
        }

        new Thread(() -> {
            ready.countDown();
            try {
                start.await();
                map.clear();
            } catch (Throwable ignored) {
            } finally {
                done.countDown();
            }
        }, "clearer").start();

        ready.await();
        start.countDown();
        done.await();

        assertEquals(0, map.size());
        assertNotNull(maxSize.get());
    }
}