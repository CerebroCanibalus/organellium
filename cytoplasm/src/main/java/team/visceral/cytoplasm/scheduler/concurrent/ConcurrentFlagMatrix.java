// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.concurrent;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * FASE 2.0 — thread-safe multi-bit flag matrix for chunk state tracking.
 *
 * <p>Vanilla MC worldgen tracks many boolean state bits per chunk via plain
 * {@code boolean} fields (e.g. {@code isDirty}, {@code hasLight}, {@code touched}).
 * When Cytoplasm parallelizes chunks (FASE 2.1+), multiple threads can read and
 * write those fields concurrently, which corrupts the bit pattern silently —
 * a chunk can appear both "dirty" and "clean", or "light ready" and "light
 * unready", depending on thread interleaving. C2ME's
 * {@code c2me-fixes-worldgen-threading-issues} module exposes
 * {@code ConcurrentFlagMatrix} as the primitive to fix this: pack related
 * bits into a single {@link AtomicInteger} and access them via bitmasks, so
 * every read-modify-write is atomic by virtue of {@code getAndUpdate} or
 * {@code compareAndSet}.</p>
 *
 * <p><b>This class is the Cytoplasm version</b>. It packs up to 32 named
 * flags per instance into a single {@code AtomicInteger}, providing lock-free
 * thread-safe access from any number of concurrent threads. The vanilla
 * integration (in {@code organellium-neoforge}) wraps vanilla chunk-level
 * flags in {@code ConcurrentFlagMatrix} via mixin patches, e.g. replacing
 * {@code ChunkAccess.isUnsaved()} with a flag read from this matrix.</p>
 *
 * <p><b>Multiplayer-first design</b>: a vanilla server has more concurrent
 * threads than singleplayer (per-player view distance updates, async chunk
 * I/O, fastNoise workers, etc.). The matrix uses {@link AtomicInteger} (a
 * single 32-bit atomic) so all flag operations are LOCK-FREE — no mutex,
 * no lock el, wait, <b>no lock-induced priority inversion on the server thread</b>.</p>
 *
 * <p><b>Pure logic, zero Minecraft dependency</b> — lives in Cytoplasm so it
 * can be reused by mods, server tools, or future GPU paths.</p>
 */
public final class ConcurrentFlagMatrix {

    /** Maximum flags per matrix (limited by AtomicInteger's 32 bits). */
    public static final int MAX_FLAGS = 32;

    private final String name;
    private final int maxFlags;
    private final AtomicInteger bits = new AtomicInteger(0);
    /** Counter of {@code setFlag} / {@code clearFlag} calls (for telemetry). */
    private final AtomicLong writes = new AtomicLong();
    /** Counter of {@code compareAndSetFlag} calls (for contention telemetry). */
    private final AtomicLong casAttempts = new AtomicLong();
    /** Counter of {@code compareAndSetFlag} failures (CAS-contention indicator). */
    private final AtomicLong casFailures = new AtomicLong();

    /**
     * Creates a matrix with a name (for {@link #report}) and the default 32-bit
     * capacity. Flags 0..31 are usable.
     */
    public ConcurrentFlagMatrix(String name) {
        this(name, MAX_FLAGS);
    }

    /**
     * Creates a matrix with a name and a custom flag capacity (up to 32).
     * Lower capacity means stricter validation of flag indices.
     */
    public ConcurrentFlagMatrix(String name, int maxFlags) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("matrix name must be non-empty");
        }
        if (maxFlags < 1 || maxFlags > MAX_FLAGS) {
            throw new IllegalArgumentException(
                    "maxFlags must be in [1, " + MAX_FLAGS + "], got " + maxFlags);
        }
        this.name = name;
        this.maxFlags = maxFlags;
    }

    /**
     * Reads the value of the flag at {@code flagIndex} (0-based).
     *
     * @throws IndexOutOfBoundsException if flagIndex is negative or >= maxFlags
     */
    public boolean getFlag(int flagIndex) {
        if (flagIndex < 0 || flagIndex >= this.maxFlags) {
            throw new IndexOutOfBoundsException(
                    "flagIndex " + flagIndex + " out of range [0, " + this.maxFlags + ")");
        }
        return (this.bits.get() & (1 << flagIndex)) != 0;
    }

    /**
     * Sets the flag at {@code flagIndex} to {@code true} (sets the bit).
     * Idempotent — re-setting an already-set flag is a no-op for the bit but
     * still counts as a write for telemetry.
     *
     * @return the new value of the flag (always {@code true}).
     */
    public boolean setFlag(int flagIndex) {
        validateIndex(flagIndex);
        this.writes.incrementAndGet();
        this.bits.updateAndGet(b -> b | (1 << flagIndex));
        return true;
    }

    /**
     * Clears the flag at {@code flagIndex} (clears the bit).
     *
     * @return the new value of the flag (always {@code false}).
     */
    public boolean clearFlag(int flagIndex) {
        validateIndex(flagIndex);
        this.writes.incrementAndGet();
        this.bits.updateAndGet(b -> b & ~(1 << flagIndex));
        return false;
    }

    /**
     * Compare-and-set on the flag at {@code flagIndex}. Atomically:
     * if the flag currently equals {@code expected}, sets it to {@code newValue}.
     * Multiplayer: lock-free; safe under N concurrent workers.
     *
     * @return {@code true} if the flag was updated; {@code false} if the
     *         CAS failed (current value did not equal {@code expected}).
     */
    public boolean compareAndSetFlag(int flagIndex, boolean expected, boolean newValue) {
        validateIndex(flagIndex);
        this.casAttempts.incrementAndGet();
        int bit = 1 << flagIndex;
        int expectedBits = expected ? bit : 0;
        int newBits = newValue ? bit : 0;
        // First attempt: optimistic
        while (true) {
            int current = this.bits.get();
            int currentFlag = (current & bit) != 0 ? bit : 0;
            if (currentFlag != expectedBits) {
                this.casFailures.incrementAndGet();
                return false;
            }
            int updated = (current & ~bit) | newBits;
            if (this.bits.compareAndSet(current, updated)) {
                return true;
            }
            // CAS failed — another thread changed the bits. Re-read and retry.
            // Bounded retry count to avoid livelock under extreme contention.
            // In practice, two concurrent CASes on a 32-bit int almost never
            // require more than 2-3 retries. We bound at 8 for safety.
            int retries = 0;
            while (retries++ < 8) {
                int c = this.bits.get();
                int f = (c & bit) != 0 ? bit : 0;
                if (f != expectedBits) {
                    this.casFailures.incrementAndGet();
                    return false;
                }
                int u = (c & ~bit) | newBits;
                if (this.bits.compareAndSet(c, u)) {
                    return true;
                }
            }
            this.casFailures.incrementAndGet();
            return false;
        }
    }

    /**
     * Atomic snapshot of all 32 (or maxFlags) flag bits.
     * Use sparingly — multiple flags can change between this call and
     * subsequent per-flag reads (no inter-flag consistency guarantee).
     */
    public int snapshot() {
        return this.bits.get();
    }

    /** Returns whether ANY flag is currently set. */
    public boolean anyFlagSet() {
        return this.bits.get() != 0;
    }

    /** Returns whether ALL flags (0..maxFlags-1) are currently set. */
    public boolean allFlagsSet() {
        int allMask = (1 << this.maxFlags) - 1;
        return (this.bits.get() & allMask) == allMask;
    }

    /** Resets all flags to 0 (does NOT reset telemetry counters). */
    public void clearAllFlags() {
        this.bits.set(0);
    }

    public String name() {
        return this.name;
    }

    public int maxFlags() {
        return this.maxFlags;
    }

    public long writeCount() {
        return this.writes.get();
    }

    public long casAttemptCount() {
        return this.casAttempts.get();
    }

    public long casFailureCount() {
        return this.casFailures.get();
    }

    /** CAS failure ratio (0.0 = no failures; 1.0 = all failed). */
    public double casFailureRatio() {
        long attempts = this.casAttempts.get();
        if (attempts == 0L) {
            return 0.0;
        }
        return this.casFailures.get() / (double) attempts;
    }

    /** Resets telemetry counters (does NOT reset flags). */
    public void resetCounters() {
        this.writes.set(0);
        this.casAttempts.set(0);
        this.casFailures.set(0);
    }

    private void validateIndex(int flagIndex) {
        if (flagIndex < 0 || flagIndex >= this.maxFlags) {
            throw new IndexOutOfBoundsException(
                    "flagIndex " + flagIndex + " out of range [0, " + this.maxFlags + ")");
        }
    }

    @Override
    public String toString() {
        return report();
    }

    /**
     * Single-line report: {@code ConcurrentFlagMatrix[name=X flags=Y writes=W cas_attempts=A failures=F]}.
     */
    public String report() {
        return "ConcurrentFlagMatrix[name=" + this.name
                + " flags=" + Integer.toBinaryString(this.bits.get())
                + " writes=" + this.writes.get()
                + " cas_attempts=" + this.casAttempts.get()
                + " cas_failures=" + this.casFailures.get() + "]";
    }
}