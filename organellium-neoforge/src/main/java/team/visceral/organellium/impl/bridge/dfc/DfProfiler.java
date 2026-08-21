package team.visceral.organellium.impl.bridge.dfc;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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

        // F8.4.D.6 FIX: read all values BEFORE sorting, because sumThenReset()
        // zeroes the counters and we need them for the loop that builds the table.
        // (Bug found 2026-08-21: avg and total always showed 0 because the sort
        //  lambda called sumThenReset before the loop could read the totals.)
        var snapshot = new LinkedHashMap<String, long[]>();
        for (var e : STATS.entrySet()) {
            Stats s = e.getValue();
            long total = s.totalNanos.sumThenReset();
            long calls = s.callCount.sumThenReset();
            long max = s.maxNanos;
            if (calls > 0) snapshot.put(e.getKey(), new long[]{total, calls, max});
        }
        // Sort by total time descending.
        var rows = new LinkedHashMap<String, long[]>();
        snapshot.entrySet().stream()
            .sorted(Map.Entry.<String, long[]>comparingByValue(
                Comparator.comparingLong((long[] v) -> v[0]).reversed()))
            .forEach(e -> rows.put(e.getKey(), e.getValue()));

        long grandTotal = 0L;
        long grandCalls = 0L;
        var sb = new StringBuilder(4096);
        sb.append("\n========== DFC PER-DF TIME (top to bottom: slowest first) ==========\n");
        sb.append(String.format("%-40s %10s %12s %12s %12s%n",
            "DensityFunction", "calls", "avg", "max", "total"));
        sb.append("-".repeat(90)).append('\n');
        for (var e : rows.entrySet()) {
            long[] v = e.getValue();
            long total = v[0];
            long calls = v[1];
            long max = v[2];
            double avgNs = total / (double) Math.max(calls, 1);
            sb.append(String.format("%-40s %10d %12s %12s %12s%n",
                truncate(e.getKey(), 40), calls,
                formatMicros((long) avgNs), formatMicros(max), formatMicros(total)));
            grandTotal += total;
            grandCalls += calls;
        }
        sb.append("-".repeat(90)).append('\n');
        sb.append(String.format("%-40s %10d %12s %12s %12s%n",
            "TOTAL", grandCalls,
            grandCalls > 0 ? formatMicros(grandTotal / grandCalls) : "—",
            "—",
            formatMicros(grandTotal)));
        sb.append("====================================================================\n");
        String report = sb.toString();
        LOGGER.info(report);
        writeToFile("per-df-time.txt", report);

        STATS.clear();
        GLOBAL_NANOS.reset();
        GLOBAL_CALLS.reset();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "?";
        return s.length() <= max ? s : "…" + s.substring(s.length() - (max - 1));
    }

    /** Format nanoseconds with auto-scaling so sub-ms values don't round to 0. */
    private static String formatMicros(long nanos) {
        if (nanos >= 1_000_000_000L) return String.format("%.2fs", nanos / 1_000_000_000.0);
        if (nanos >= 1_000_000L)     return String.format("%.1fms", nanos / 1_000_000.0);
        if (nanos >= 1_000L)         return String.format("%.1fµs", nanos / 1_000.0);
        // Sub-microsecond: show in nanoseconds with enough precision
        return String.format("%.0fns", (double) nanos);
    }

    /** Write a report to a log file under build/ so console truncation doesn't lose it. */
    private static void writeToFile(String filename, String content) {
        try {
            Path dir = Path.of("build");
            Files.createDirectories(dir);
            Path file = dir.resolve(filename);
            // Append so multiple fills accumulate; prefix with a separator each time.
            try (BufferedWriter w = Files.newBufferedWriter(file,
                    StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND)) {
                w.write("\n===== DFC profile dump at " + java.time.Instant.now() + " =====\n");
                w.write(content);
            }
            LOGGER.info("[DfProfiler] Full report written to: {}", file.toAbsolutePath());
        } catch (IOException e) {
            LOGGER.warn("[DfProfiler] Could not write log file: {}", e.getMessage());
        }
    }

    /** Mutable per-DF counters (LongAdder is lock-free under contention). */
    private static final class Stats {
        final LongAdder totalNanos = new LongAdder();
        final LongAdder callCount = new LongAdder();
        volatile long maxNanos;
        volatile long firstCallNanos;
    }
}
