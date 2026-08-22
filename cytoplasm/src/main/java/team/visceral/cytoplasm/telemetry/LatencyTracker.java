package team.visceral.cytoplasm.telemetry;

import it.unimi.dsi.fastutil.longs.LongArrayList;

import java.util.Locale;

/**
 * Tracks latency samples and reports percentile statistics (p50/p95/p99).
 *
 * <p>Pure logic, no Minecraft dependency — the same percentile pattern used by
 * {@code ChunkLifecycleMetrics} in the renderer, extracted so any subsystem
 * (server tick, worldgen phases, audio) can reuse it.</p>
 *
 * <p>Thread-safe since 2026-08-22 (W2 threading): worldgen phases now run
 * concurrently on offloader workers, so multiple threads call {@code addNanos}
 * on the SAME tracker. All public methods synchronize on {@code this}. The
 * overhead is negligible at telemetry volume (~12 samples per chunk).</p>
 */
// [DELTA] — Cytoplasm: telemetría transversal de latencias (percentiles).
public class LatencyTracker {
    private static final double MS_PER_NS = 1.0 / 1_000_000.0;

    private final LongArrayList samples = new LongArrayList();

    /**
     * Records a latency in nanoseconds. Values where {@code end <= start} are ignored
     * (defensive: stale or non-monotonic clocks should never corrupt the report).
     */
    public synchronized void addNanos(long startNanos, long endNanos) {
        if (endNanos <= startNanos) {
            return;
        }
        this.samples.add(endNanos - startNanos);
    }

    /** Records a latency already expressed in nanoseconds. */
    public synchronized void addSampleNanos(long nanos) {
        if (nanos <= 0) {
            return;
        }
        this.samples.add(nanos);
    }

    public synchronized void clear() {
        this.samples.clear();
    }

    public synchronized boolean isEmpty() {
        return this.samples.isEmpty();
    }

    public synchronized int size() {
        return this.samples.size();
    }

    /**
     * Returns the given percentile in milliseconds, or {@code 0.0} when no samples exist.
     */
    public synchronized double percentileMs(double p) {
        if (this.samples.isEmpty()) {
            return 0.0;
        }
        long[] sorted = this.samples.toLongArray();
        it.unimi.dsi.fastutil.longs.LongArrays.quickSort(sorted);
        return percentileMs(sorted, p);
    }

    /** p50 in ms. */
    public double p50Ms() {
        return percentileMs(0.50);
    }

    /** p95 in ms. */
    public double p95Ms() {
        return percentileMs(0.95);
    }

    /** p99 in ms. */
    public double p99Ms() {
        return percentileMs(0.99);
    }

    /**
     * Formats the current distribution as {@code p50=… p95=… p99=… n=…}.
     * Returns {@code "n/a"} when there are no samples.
     */
    public synchronized String format() {
        if (this.samples.isEmpty()) {
            return "n/a";
        }
        long[] sorted = this.samples.toLongArray();
        it.unimi.dsi.fastutil.longs.LongArrays.quickSort(sorted);
        return String.format(Locale.ROOT,
                "p50=%.2f p95=%.2f p99=%.2f n=%d",
                percentileMs(sorted, 0.50),
                percentileMs(sorted, 0.95),
                percentileMs(sorted, 0.99),
                sorted.length);
    }

    private static double percentileMs(long[] sorted, double p) {
        if (sorted.length == 1) {
            return sorted[0] * MS_PER_NS;
        }
        double index = p * (sorted.length - 1);
        int lower = (int) Math.floor(index);
        int upper = (int) Math.ceil(index);
        if (lower == upper) {
            return sorted[lower] * MS_PER_NS;
        }
        double weight = index - lower;
        return (sorted[lower] * (1.0 - weight) + sorted[upper] * weight) * MS_PER_NS;
    }
}
