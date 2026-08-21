package team.visceral.organellium.impl.bridge.dfc;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * F8.4.D.1: Thread-safe profiler that records time spent inside each
 * compiled density function. Designed to be cheap (lock-free counters)
 * and to produce a readable summary at the end of a fill, not a soup
 * of raw nanoseconds.
 */
// [DELTA] — F8.4.D.1: profiler legible por-DF para el fill del engine.
public final class DfProfiler {

    private static final Logger LOGGER = LoggerFactory.getLogger("DfProfiler");

    /** Per-DF stats: name → (total nanos, call count). */
    private static final ConcurrentHashMap<String, Stats> STATS = new ConcurrentHashMap<>();

    /** Global totals for sanity checking. */
    private static final LongAdder GLOBAL_NANOS = new LongAdder();
    private static final LongAdder GLOBAL_CALLS = new LongAdder();

    /** Enable via -Dorganellium.dfc.profile=true (re-checked each call). */
    public static boolean isEnabled() {
        // Use System.getProperty to defeat JVM-level caching of getBoolean().
        return "true".equalsIgnoreCase(System.getProperty("organellium.dfc.profile"));
    }

    /** Kept for backwards-compatibility with call sites that already check it once. */
    public static final boolean ENABLED = isEnabled();

    private DfProfiler() {}

    /** Record one compute() call under the given DF name. */
    public static void record(String name, long nanos) {
        if (!isEnabled()) return;
        GLOBAL_NANOS.add(nanos);
        GLOBAL_CALLS.increment();
        Stats s = STATS.computeIfAbsent(name, k -> new Stats());
        s.totalNanos.add(nanos);
        s.callCount.increment();
        if (s.maxNanos < nanos) s.maxNanos = nanos;
        if (s.firstCallNanos == 0) s.firstCallNanos = nanos;
    }

    /** Convenience: time a Runnable and record under the given name. */
    public static void time(String name, Runnable body) {
        if (!isEnabled()) { body.run(); return; }
        long t0 = System.nanoTime();
        try { body.run(); } finally {
            record(name, System.nanoTime() - t0);
        }
    }

    /** Cheap introspection for sanity-checking from other code. */
    public static String peekStats() {
        return "calls=" + GLOBAL_CALLS.sum()
            + " unique_dfs=" + STATS.size()
            + " total_nanos=" + GLOBAL_NANOS.sum();
    }

    /**
     * Print a readable, table-formatted summary of every DF that was
     * measured. Call once at the end of a fill.
     */
    public static void dumpAndReset() {
        if (!isEnabled() || STATS.isEmpty()) return;

        // Snapshot and sort by total time descending.
        var rows = new LinkedHashMap<String, Stats>();
        STATS.entrySet().stream()
            .sorted(Map.Entry.<String, Stats>comparingByValue(
                Comparator.comparingLong((Stats s) -> s.totalNanos.sumThenReset()).reversed()))
            .forEach(e -> rows.put(e.getKey(), e.getValue()));

        long grandTotal = 0L;
        long grandCalls = 0L;
        var sb = new StringBuilder(4096);
        sb.append("\n========== DFC PER-DF TIME (top to bottom: slowest first) ==========\n");
        sb.append(String.format("%-40s %10s %8s %10s %10s%n",
            "DensityFunction", "calls", "avg_us", "max_us", "total_ms"));
        sb.append("-".repeat(86)).append('\n');
        for (var e : rows.entrySet()) {
            Stats s = e.getValue();
            long total = s.totalNanos.sumThenReset();
            long calls = s.callCount.sumThenReset();
            if (calls == 0) continue;
            long avgUs = (total / calls) / 1_000;
            long maxUs = s.maxNanos / 1_000;
            long totalMs = total / 1_000_000;
            sb.append(String.format("%-40s %10d %8d %10d %10d%n",
                truncate(e.getKey(), 40), calls, avgUs, maxUs, totalMs));
            grandTotal += total;
            grandCalls += calls;
        }
        sb.append("-".repeat(86)).append('\n');
        sb.append(String.format("%-40s %10d %8d %10s %10d%n",
            "TOTAL", grandCalls,
            grandCalls > 0 ? (grandTotal / grandCalls) / 1_000 : 0,
            "—",
            grandTotal / 1_000_000));
        sb.append("====================================================================\n");
        LOGGER.info(sb.toString());

        STATS.clear();
        GLOBAL_NANOS.reset();
        GLOBAL_CALLS.reset();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "?";
        return s.length() <= max ? s : "…" + s.substring(s.length() - (max - 1));
    }

    /** Mutable per-DF counters (LongAdder is lock-free under contention). */
    private static final class Stats {
        final LongAdder totalNanos = new LongAdder();
        final LongAdder callCount = new LongAdder();
        volatile long maxNanos;
        volatile long firstCallNanos;
    }
}
