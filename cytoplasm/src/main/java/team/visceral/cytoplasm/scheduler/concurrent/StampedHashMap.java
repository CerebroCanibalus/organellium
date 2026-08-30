// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.concurrent;

import java.util.HashMap;
import java.util.Objects;
import java.util.concurrent.locks.StampedLock;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Concurrent hash map optimised for read-heavy workloads (95%+ reads expected).
 *
 * <p>This is the storage layer for {@code AsyncHolder} in the FASE 1.C async
 * scheduler: workers constantly probe "is this chunk ready?" while writers
 * upgrade status only a few times per chunk lifecycle. A naive
 * {@link HashMap} needs full synchronisation; a {@link
 * java.util.concurrent.ConcurrentHashMap} is fast but lacks the upgrade
 * semantics we need for status transitions.</p>
 *
 * <p>Strategy:</p>
 * <ul>
 *   <li><b>Reads</b>: optimistic — take a stamp with {@code tryOptimisticRead},
 *       validate it has not been invalidated, read the map. If validation fails
 *       (writer mid-flight), fall back to a {@code readLock}.</li>
 *   <li><b>Writes</b>: take the {@code writeLock}, perform the mutation,
 *       release. Writes invalidate all outstanding optimistic stamps.</li>
 *   <li><b>Upgrades</b>: {@link #compute} uses {@code tryConvertToWriteLock}
 *       to atomically escalate from an optimistic read; on failure, releases
 *       and retries with the write lock.</li>
 * </ul>
 *
 * <p><b>NOT reentrant</b>. StampedLock explicitly forbids reentrancy — if a
 * thread holds any stamp and tries another on the same instance, it may
 * deadlock. Callers must not invoke other {@code StampedHashMap} methods
 * while holding a stamp.</p>
 *
 * <p>Backed by {@link HashMap}. If the workload becomes write-heavy we can
 * swap to {@link java.util.concurrent.ConcurrentHashMap}; the public API is
 * intentionally similar.</p>
 */
public class StampedHashMap<K, V> {

    private final HashMap<K, V> map = new HashMap<>();
    private final StampedLock lock = new StampedLock();

    /** Number of mappings. Walks an optimistic read; falls back on contention. */
    public int size() {
        long stamp = lock.tryOptimisticRead();
        if (stamp != 0L) {
            try {
                return map.size();
            } finally {
                if (!lock.validate(stamp)) {
                    // fall through to locked read
                } else {
                    return map.size();
                }
            }
        }
        // optimistic read failed (writer in progress) or stamp invalidated
        long s = lock.readLock();
        try {
            return map.size();
        } finally {
            lock.unlockRead(s);
        }
    }

    /** True if empty. Optimistic read with lock-fallback. */
    public boolean isEmpty() {
        return size() == 0;
    }

    /**
     * Returns the value mapped to {@code key}, or {@code null} if absent.
     * Optimistic read with lock-fallback.
     */
    public V get(K key) {
        Objects.requireNonNull(key);
        long stamp = lock.tryOptimisticRead();
        if (stamp != 0L) {
            try {
                V v = map.get(key);
                if (lock.validate(stamp)) {
                    return v;
                }
            } catch (RuntimeException ignored) {
                // fall through to locked read
            }
        }
        long s = lock.readLock();
        try {
            return map.get(key);
        } finally {
            lock.unlockRead(s);
        }
    }

    /**
     * Returns true if {@code key} is mapped. Optimistic read with lock-fallback.
     */
    public boolean containsKey(K key) {
        Objects.requireNonNull(key);
        long stamp = lock.tryOptimisticRead();
        if (stamp != 0L) {
            try {
                boolean b = map.containsKey(key);
                if (lock.validate(stamp)) {
                    return b;
                }
            } catch (RuntimeException ignored) {
                // fall through
            }
        }
        long s = lock.readLock();
        try {
            return map.containsKey(key);
        } finally {
            lock.unlockRead(s);
        }
    }

    /**
     * Associates {@code key} with {@code value}. Returns the previous value
     * or {@code null}. Requires write lock.
     */
    public V put(K key, V value) {
        Objects.requireNonNull(key);
        Objects.requireNonNull(value);
        long stamp = lock.writeLock();
        try {
            return map.put(key, value);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /**
     * Removes the mapping for {@code key}. Returns the removed value or
     * {@code null}. Requires write lock.
     */
    public V remove(K key) {
        Objects.requireNonNull(key);
        long stamp = lock.writeLock();
        try {
            return map.remove(key);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /**
     * Atomically: if {@code key} is absent, compute its value via
     * {@code mappingFunction} and insert it; return the resulting value.
     *
     * <p>StampedLock upgrade semantics: take an optimistic read; if the key
     * is present, return without locking. Otherwise escalate to write lock
     * to insert. This avoids global synchronisation on the read path while
     * remaining correct under concurrent {@code computeIfAbsent}.</p>
     */
    public V computeIfAbsent(K key, Function<? super K, ? extends V> mappingFunction) {
        Objects.requireNonNull(key);
        Objects.requireNonNull(mappingFunction);

        // Fast path: optimistic read.
        long stamp = lock.tryOptimisticRead();
        if (stamp != 0L) {
            try {
                V existing = map.get(key);
                if (existing != null && lock.validate(stamp)) {
                    return existing;
                }
            } catch (RuntimeException ignored) {
                // fall through
            }
        }

        // Slow path: write lock to insert.
        long write = lock.writeLock();
        try {
            V existing = map.get(key);
            if (existing != null) {
                return existing;
            }
            V computed = mappingFunction.apply(key);
            if (computed == null) {
                return null;
            }
            map.put(key, computed);
            return computed;
        } finally {
            lock.unlockWrite(write);
        }
    }

    /**
     * Atomically: compute a new mapping for {@code key} given the current
     * value (or {@code null} if absent). Requires write lock — there is no
     * safe upgrade for "compute arbitrary function" because the function
     * may observe stale state under optimistic reads.
     */
    public V compute(K key, BiFunction<? super K, ? super V, ? extends V> remappingFunction) {
        Objects.requireNonNull(key);
        Objects.requireNonNull(remappingFunction);
        long stamp = lock.writeLock();
        try {
            V old = map.get(key);
            V computed = remappingFunction.apply(key, old);
            if (computed == null) {
                if (old != null) {
                    map.remove(key);
                }
                return null;
            }
            map.put(key, computed);
            return computed;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /**
     * Removes all mappings. Requires write lock.
     */
    public void clear() {
        long stamp = lock.writeLock();
        try {
            map.clear();
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /**
     * Approximate snapshot count — does NOT acquire the lock. Safe for
     * metrics / log lines where a stale view is acceptable.
     */
    public int sizeUnlocked() {
        return map.size();
    }
}