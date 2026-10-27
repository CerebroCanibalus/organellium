// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.observer;

import team.visceral.cytoplasm.telemetry.LatencyTracker;

import java.util.Locale;

/**
 * FASE 1.F.5 — single-phase telemetry for vanilla worldgen observers.
 *
 * <p>Wraps a {@link LatencyTracker} with a phase name and accumulates per-phase
 * statistics. Pure logic, zero Minecraft dependency — Cytoplasm stays a clean
 * java-library. The integration glue (in {@code organellium-neoforge}) feeds
 * {@link #recordNanos} from {@code ChunkStepMixin} at the {@code @At("RETURN")}
 * injection point with the elapsed time of the synchronous phase dispatch.</p>
 *
 * <p>This is observation-only: vanilla continues to be the single source of
 * truth for chunk generation. The observer NEVER executes a phase itself —
 * it only records durations. There is therefore zero risk of bit-exact
 * divergence, zero risk of breaking vanilla worldgen, and the overhead
 * outside the harness run is a single volatile-read per phase end.</p>
 *
 * <p>Use {@link VanillaPhaseObserver#getInstance()} as a global registry.
 * Phases are auto-discovered on first observation (no need to pre-register);
 * looking up an unobserved phase returns an empty stats holder, not null.</p>
 */
public final class PhaseStats {

    private final String name;
    private final LatencyTracker tracker;
    private long totalNanos;

    /**
     * @param name canonical phase name (e.g. {@code "NOISE"}, {@code "SURFACE"},
     *              {@code "CARVERS"}, {@code "FEATURES"}, {@code "BIOMES"}).
     *              Comparison with other stats is done by exact string equality
     *              (callers are expected to canonicalise to upper-case before
     *              calling).
     */
    public PhaseStats(String name) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("phase name must be non-empty");
        }
        this.name = name;
        this.tracker = new LatencyTracker();
        this.totalNanos = 0L;
    }

    /** Records a single observation of phase duration in nanoseconds. */
    public synchronized void recordNanos(long nanos) {
        if (nanos <= 0L) {
            return;
        }
        this.tracker.addSampleNanos(nanos);
        this.totalNanos += nanos;
    }

    /** Phase name (canonicalised by caller). */
    public String name() {
        return this.name;
    }

    /** Number of samples recorded so far. */
    public synchronized int count() {
        return this.tracker.size();
    }

    /** Total accumulated time across all samples, in nanoseconds. */
    public synchronized long totalNanos() {
        return this.totalNanos;
    }

    /** Mean phase duration in milliseconds (0.0 if empty). */
    public synchronized double meanMs() {
        if (this.tracker.isEmpty()) {
            return 0.0;
        }
        return (this.totalNanos / (double) this.tracker.size()) * 1.0e-6;
    }

    /** p50 in milliseconds (0.0 if empty). */
    public synchronized double p50Ms() {
        return this.tracker.p50Ms();
    }

    /** p95 in milliseconds (0.0 if empty). */
    public synchronized double p95Ms() {
        return this.tracker.p95Ms();
    }

    /** p99 in milliseconds (0.0 if empty). */
    public synchronized double p99Ms() {
        return this.tracker.p99Ms();
    }

    /** Resets all samples (used by the harness for fresh per-flight runs). */
    public synchronized void reset() {
        this.tracker.clear();
        this.totalNanos = 0L;
    }

    /**
     * Compact {@code name=… p50=… p95=… p99=… mean=… n=…} report.
     * Returns {@code "name=<phase> n/a"} when no samples are present.
     */
    public synchronized String format() {
        if (this.tracker.isEmpty()) {
            return String.format(Locale.ROOT, "name=%s n/a", this.name);
        }
        return String.format(Locale.ROOT,
                "name=%s p50=%.3f p95=%.3f p99=%.3f mean=%.3f n=%d",
                this.name,
                p50Ms(),
                p95Ms(),
                p99Ms(),
                meanMs(),
                count());
    }

    @Override
    public String toString() {
        return format();
    }
}