// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.concurrent;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * FASE 2.0 — thread-safe random tracking for vanilla worldgen threads.
 *
 * <p>Vanilla MC worldgen uses {@link java.util.concurrent.ThreadLocalRandom}
 * (JDK's thread-local pseudo-random) for stochastic terrain features. The JDK
 * implementation IS thread-safe by contract (each thread has its own seed), but
 * it has NO INVARIANT about which thread may legitimately access it — any thread
 * can call {@code ThreadLocalRandom.current()} and corrupt the per-chunk seed
 * state when chunks are generated on a pool of workers.</p>
 *
 * <p>Specifically: vanilla's worldgen code paths store the per-chunk
 * {@code RandomSource} in {@code ThreadLocal}-style structures, and assume that
 * the current thread is the one driving the chunk. When C2ME / Organellium
 * parallelizes chunks, vanilla's per-chunk state may end up being touched from
 * the wrong worker, which manifests as silent corruption (different seeds than
 * expected, biome-noise mismatches, feature placement off by hundreds of blocks).</p>
 *
 * <p><b>This class is the Cytoplasm detection primitive</b>. It maintains a
 * thread-id whitelist of threads that are considered "worldgen safe" — those
 * that legitimately own random state for chunk generation. The vanilla
 * integration (in {@code organellium-neoforge}) calls
 * {@link #markThreadSafe} from {@code WorldgenWorkerPool.start()} for each
 * Cytoplasm worker thread; a separate mixin also marks the vanilla
 * {@code ChunkMap} executor threads.</p>
 *
 * <p><b>Detection is opt-in via {@code -Dorganellium.cyt.threadcheck=true}</b>.
 * Default is OFF so production runs never throw unexpected AssertionErrors.
 * When ON, any code path that calls {@link #assertThreadSafe()} from a thread
 * NOT in the whitelist triggers a clean AssertionError with thread id, stack
 * trace, and a hint pointing at the offending vanilla call.</b></p>
 *
 * <p><b>Multiplayer-first design</b>: a vanilla server has more concurrent
 * threads than singleplayer (per-player view distance computation, async chunk
 * loading, etc.). Without this safety net, parallelizing chunks in FASE 2.1+
 * would silently corrupt terrain for players far from the world origin. The
 * whitelist makes the implicit "any thread can own random state" assumption
 * explicit, so that future FASE 2 work can parallelize safely.</p>
 *
 * <p><b>Pure logic, zero Minecraft dependency</b> — lives in Cytoplasm so it
 * can be reused by mods, server tools, or future GPU paths. The vanilla
 * integration (mixin hooks, executor registration) lives in
 * {@code organellium-neoforge/impl/mixin/features/threading-fixes/}.</p>
 */
public final class CheckedThreadLocalRandom {

    /** Singleton instance — the only tracker across the JVM. */
    private static final CheckedThreadLocalRandom INSTANCE = new CheckedThreadLocalRandom();

    /**
     * Thread ids that are considered worldgen-safe. Uses a ConcurrentHashMap-backed
     * Set (keySet) so registration and lookup are both lock-free for the common
     * case (assertions against a stable set after startup).
     */
    private final Set<Long> safeThreads = Collections.newSetFromMap(new ConcurrentHashMap<>());

    /** Counter of thread-safety assertions performed (for telemetry). */
    private final AtomicLong assertionCount = new AtomicLong();

    /** Counter of AssertionError throws (when violations are detected). */
    private final AtomicLong violationCount = new AtomicLong();

    /** Volatile flag: when false, {@link #assertThreadSafe} is a no-op. */
    private volatile boolean enabled = false;

    private CheckedThreadLocalRandom() {
    }

    public static CheckedThreadLocalRandom getInstance() {
        return INSTANCE;
    }

    /** Enables detection. Idempotent. */
    public void enable() {
        this.enabled = true;
    }

    /** Disables detection. Idempotent. {@link #assertThreadSafe} becomes a no-op. */
    public void disable() {
        this.enabled = false;
    }

    /** Whether detection is currently enabled. */
    public boolean isEnabled() {
        return this.enabled;
    }

    /**
     * Registers the current thread as worldgen-safe. Called by worker-pool
     * startup hooks (e.g. {@code WorldgenWorkerPool.start()} for each
     * {@code PriorityExecutorPool} BUILD-lane worker) and by vanilla
     * integration mixins that mark the {@code ChunkMap} executor threads.
     *
     * <p>Idempotent — calling twice with the same thread is a no-op.</p>
     */
    public void markThreadSafe() {
        this.safeThreads.add(Thread.currentThread().getId());
    }

    /** Registers an arbitrary thread id (for tests / external callers). */
    public void markThreadSafe(long threadId) {
        this.safeThreads.add(threadId);
    }

    /**
     * Removes the current thread from the safe whitelist. Called when a
     * worker thread is retired (pool shutdown).
     */
    public void markThreadUnsafe() {
        this.safeThreads.remove(Thread.currentThread().getId());
    }

    /** Removes an arbitrary thread id. */
    public void markThreadUnsafe(long threadId) {
        this.safeThreads.remove(threadId);
    }

    /** Clears the entire whitelist (test reset). */
    public void clear() {
        this.safeThreads.clear();
    }

    /** Returns the number of threads currently registered as safe. */
    public int safeThreadCount() {
        return this.safeThreads.size();
    }

    /** Returns whether the current thread is registered as worldgen-safe. */
    public boolean isCurrentThreadSafe() {
        return this.safeThreads.contains(Thread.currentThread().getId());
    }

    /**
     * Asserts that the current thread is registered as worldgen-safe. When
     * detection is disabled, this is a no-op (zero overhead in production).
     *
     * <p>When detection is enabled and the current thread is NOT in the
     * whitelist, throws {@link AssertionError} with:
     * <ul>
     *   <li>the offending thread id + name</li>
     *   <li>a hint pointing at vanilla {@code ThreadLocalRandom.current()} usage</li>
     *   <li>the top of the stack trace (where the assertion was thrown)</li>
     * </ul></p>
     *
     * <p>This is the function called by vanilla integration points BEFORE
     * accessing the per-chunk random state.</p>
     *
     * @throws AssertionError if detection is on and the current thread is unsafe
     */
    public void assertThreadSafe() {
        if (!this.enabled) {
            return;
        }
        assertionCount.incrementAndGet();
        long tid = Thread.currentThread().getId();
        if (this.safeThreads.contains(tid)) {
            return;
        }
        violationCount.incrementAndGet();
        Thread t = Thread.currentThread();
        AssertionError err = new AssertionError(
                "Thread-unsafe random access detected: thread " + tid +
                " (" + t.getName() + ") is not registered as worldgen-safe.\n" +
                "  Vanilla ThreadLocalRandom.current() is being called from a thread\n" +
                "  that Cytoplasm parallelization cannot guarantee per-chunk ownership for.\n" +
                "  Register the thread via CheckedThreadLocalRandom.markThreadSafe() at\n" +
                "  worker startup, or guard the random access to vanilla's single-threaded\n" +
                "  assumption (chunk generation must run on the marked executor).\n" +
                "  Stack (top 5 frames):\n" +
                "    " + t.getStackTrace()[0] +
                (t.getStackTrace().length > 1 ? "\n    " + t.getStackTrace()[1] : "") +
                (t.getStackTrace().length > 2 ? "\n    " + t.getStackTrace()[2] : "") +
                (t.getStackTrace().length > 3 ? "\n    " + t.getStackTrace()[3] : "") +
                (t.getStackTrace().length > 4 ? "\n    " + t.getStackTrace()[4] : ""));
        throw err;
    }

    /** Telemetry: total assertions performed since {@link #enable}. */
    public long assertionCount() {
        return this.assertionCount.get();
    }

    /** Telemetry: total violations detected since {@link #enable}. */
    public long violationCount() {
        return this.violationCount.get();
    }

    /** Resets telemetry counters (does NOT clear whitelist). */
    public void resetCounters() {
        this.assertionCount.set(0);
        this.violationCount.set(0);
    }

    /**
     * Returns the current state as a human-readable single-line report.
     * Format: {@code CheckedThreadLocalRandom[enabled=X safe=N assertions=A violations=V]}.
     */
    public String report() {
        return "CheckedThreadLocalRandom[enabled=" + this.enabled
                + " safe=" + this.safeThreads.size()
                + " assertions=" + this.assertionCount.get()
                + " violations=" + this.violationCount.get() + "]";
    }
}