// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.engine.bridge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * FASE 2.1 — default Cytoplasm {@link ChunkSystem} implementation.
 *
 * <p>This is a self-contained, thread-safe, zero-MC-deps implementation that:
 * <ul>
 *   <li>{@link #orderChunks} returns the input set unchanged in iteration order
 *       (no reorder) but records the call for telemetry.</li>
 *   <li>{@link #onBeforeSchedule} and {@link #onChunkComplete} record per-key
 *       timestamps and elapsed nanos, exposed via {@link #snapshot()} for tests
 *       and {@code /organellium engine status}.</li>
 *   <li>{@link #isActive} returns {@code false} by default; subclasses (or
 *       FASE 2.2+) can switch to {@code true} once they actually drive
 *       scheduling rather than just observe.</li>
 * </ul>
 *
 * <p>Designed as the {@code "vanilla in charge, Cytoplasm watches"} default.
 * The host plug-in (in {@code organellium-neoforge}) installs this system,
 * calls {@link #orderChunks} from the vanilla scheduling hook, and reports
 * the recorded metrics via the engine bridge report. Replacing this with an
 * active implementation (FASE 2.2) is then a matter of swapping the plugged
 * implementation.</p>
 *
 * <p>Multiplayer-first: thread-safe under concurrent vanilla workers
 * accessing different chunks. The per-key map is concurrent; counters are
 * atomic; the snapshot is best-effort (counters may interleave).</p>
 */
public class DefaultChunkSystem<K> implements ChunkSystem<K> {

    /** Counter of {@link #orderChunks} calls (telemetry). */
    private final AtomicLong orderCalls = new AtomicLong();
    /** Counter of {@link #onBeforeSchedule} calls (telemetry). */
    private final AtomicLong beforeCalls = new AtomicLong();
    /** Counter of {@link #onChunkComplete} calls (telemetry). */
    private final AtomicLong completeCalls = new AtomicLong();
    /** Counter of successful completions. */
    private final AtomicLong successes = new AtomicLong();
    /** Counter of failed completions. */
    private final AtomicLong failures = new AtomicLong();
    /** Total elapsed nanos across successful completions (for averaging). */
    private final AtomicLong totalElapsedNanos = new AtomicLong();
    /** Per-key timestamp recorded by {@link #onBeforeSchedule}. */
    private final ConcurrentHashMap<K, Long> startNanos = new ConcurrentHashMap<>();
    /** Per-key elapsed nanos recorded by {@link #onChunkComplete}. */
    private final ConcurrentHashMap<K, Long> elapsedNanos = new ConcurrentHashMap<>();
    /** Volatile flag: subclasses or test rig can enable active mode. */
    private volatile boolean active = false;

    /** Creates a default system in observation-only mode ({@link #isActive()} returns false). */
    public DefaultChunkSystem() {
    }

    /**
     * Creates a default system with explicit active flag.
     * Used by tests that simulate FASE 2.2+ behaviour.
     */
    public DefaultChunkSystem(boolean active) {
        this.active = active;
    }

    @Override
    public List<K> orderChunks(Set<? extends K> candidates, ChunkPriority priority, int maxBatch) {
        orderCalls.incrementAndGet();
        if (candidates == null || candidates.isEmpty()) {
            return Collections.emptyList();
        }
        // FASE 2.1: pass-through, no reorder. FASE 2.2+ overrides this with
        // region-partitioning logic (see OrganelliumRegionScheduler).
        int cap = Math.min(maxBatch, candidates.size());
        List<K> result = new ArrayList<>(cap);
        int i = 0;
        for (K key : candidates) {
            if (i >= cap) {
                break;
            }
            result.add(key);
            i++;
        }
        return result;
    }

    @Override
    public void onBeforeSchedule(K key, ChunkPriority priority, long timestamp) {
        beforeCalls.incrementAndGet();
        if (key != null) {
            startNanos.put(key, timestamp);
        }
    }

    @Override
    public void onChunkComplete(K key, ChunkPriority priority, long elapsedNanos, boolean succeeded) {
        completeCalls.incrementAndGet();
        if (succeeded) {
            successes.incrementAndGet();
            totalElapsedNanos.addAndGet(elapsedNanos);
            if (key != null) {
                this.elapsedNanos.put(key, elapsedNanos);
            }
        } else {
            failures.incrementAndGet();
        }
        // Clean up the start timestamp regardless of outcome.
        if (key != null) {
            startNanos.remove(key);
        }
    }

    @Override
    public boolean isActive() {
        return this.active;
    }

    /** Marks the system as active. Test-only. */
    public void setActive(boolean active) {
        this.active = active;
    }

    /** Returns the elapsed nanos recorded for the given key, or 0 if absent or null. */
    public long elapsedFor(K key) {
        if (key == null) {
            return 0L;
        }
        Long v = this.elapsedNanos.get(key);
        return v == null ? 0L : v;
    }

    /** Returns the start timestamp recorded for the given key, or 0 if absent or null. */
    public long startTimeFor(K key) {
        if (key == null) {
            return 0L;
        }
        Long v = this.startNanos.get(key);
        return v == null ? 0L : v;
    }

    public long orderCallCount() {
        return this.orderCalls.get();
    }

    public long beforeCallCount() {
        return this.beforeCalls.get();
    }

    public long completeCallCount() {
        return this.completeCalls.get();
    }

    public long successCount() {
        return this.successes.get();
    }

    public long failureCount() {
        return this.failures.get();
    }

    /** Mean elapsed nanos across successful completions (0 when none). */
    public double meanElapsedNanos() {
        long s = this.successes.get();
        if (s == 0) {
            return 0.0;
        }
        return this.totalElapsedNanos.get() / (double) s;
    }

    /** Telemetry snapshot (counters only; per-key maps are not included for brevity). */
    public String snapshot() {
        return "DefaultChunkSystem[active=" + this.active
                + " order=" + this.orderCalls.get()
                + " before=" + this.beforeCalls.get()
                + " complete=" + this.completeCalls.get()
                + " success=" + this.successes.get()
                + " fail=" + this.failures.get()
                + " mean_ns=" + (long) meanElapsedNanos() + "]";
    }

    @Override
    public String status() {
        return snapshot();
    }

    /** Clears all telemetry counters and per-key records (test reset). */
    public void reset() {
        this.orderCalls.set(0);
        this.beforeCalls.set(0);
        this.completeCalls.set(0);
        this.successes.set(0);
        this.failures.set(0);
        this.totalElapsedNanos.set(0);
        this.startNanos.clear();
        this.elapsedNanos.clear();
    }
}