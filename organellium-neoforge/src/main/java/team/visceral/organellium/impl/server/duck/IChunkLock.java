// [DELTA] Organellium (2026-09-11) - Module: neoforge - FASE 2.8.B
package team.visceral.organellium.impl.server.duck;

/**
 * FASE 2.8.B — per-chunk lock to serialise Cytoplasm worker access to a
 * {@code ChunkHolder}.
 *
 * <p>Ported from C2ME's {@code IChunkLock} pattern (chunk-level lock).
 * When two Cytoplasm workers try to mutate the same chunk concurrently,
 * the lock serialises them. Workers operating on DIFFERENT chunks do NOT
 * block on this lock — that's where the parallelism lives.</p>
 *
 * <p>Innovation vs C2ME: C2ME uses ReentrantLock + lock()/unlock() with
 * per-thread state machine debugging overhead. We use Java's
 * {@link java.util.concurrent.locks.StampedLock} which has optimistic
 * read mode (CAS-only, no lock) for cases where the caller only needs
 * to check if the lock is held (e.g. validation passes). Lock upgrade
 * to write mode is O(1) and lock-free reads are CPU-cheap.</p>
 *
 * <p>Multiplayer-first: the lock is per-chunk-position, not per-server,
 * so multiple players' world loads do NOT serialise on a global lock.
 * Different chunks = parallel; same chunk = serial (correctness).</p>
 */
public interface IChunkLock {

    /**
     * Acquires the write lock (exclusive access). Returns a stamp that
     * MUST be passed to {@link #unlockWrite} when the critical section
     * ends. Blocks if any other thread holds the lock.
     */
    long organellium$acquireWriteLock();

    /**
     * Releases the write lock previously acquired via
     * {@link #acquireWriteLock}.
     *
     * @param stamp the return value from {@link #acquireWriteLock}
     */
    void organellium$releaseWriteLock(long stamp);

    /**
     * Attempts to acquire the write lock without blocking. Returns 0 if
     * the lock is held by another thread (NOT negative; 0 is the sentinel
     * for "not acquired" in {@link java.util.concurrent.locks.StampedLock}).
     *
     * <p>Use this when you can skip the work if the lock is held (e.g.,
     * a Cytoplasm upgrade that is optional and can be deferred).</p>
     */
    long organellium$tryAcquireWriteLock();

    /**
     * Tries to acquire a read lock optimistically (no CAS, just validation).
     * Returns 0 if the lock is currently held in write mode (caller should
     * fall back to {@link #organellium$acquireWriteLock} or skip).
     *
     * <p>This is the fast path for Cytoplasm workers that need to detect
     * "chunk is being mutated" without blocking.</p>
     */
    long organellium$tryOptimisticRead();

    /**
     * Validates an optimistic read stamp (returns false if the lock was
     * acquired in write mode since the optimistic read).
     */
    boolean organellium$validateOptimisticRead(long stamp);
}
