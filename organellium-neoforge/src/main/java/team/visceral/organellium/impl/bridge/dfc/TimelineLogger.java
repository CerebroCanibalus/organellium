package team.visceral.organellium.impl.bridge.dfc;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * F8.4.D.6: Append-only event log with timestamps (millis since fill start).
 * Captures outliers (e.g. a fillArray that took 8ms while the median is 0.1ms)
 * so we can see WHEN they happened — first call (JIT warmup)? last call (GC)?
 * Same call repeated? Random?
 *
 * <p>Bounded ring buffer (last N events) so we don't OOM on a long fill.</p>
 */
// [DELTA] — F8.4.D.6: línea de tiempo para detectar outliers (JIT warmup, GC, cache miss).
public final class TimelineLogger {

    private static final int CAPACITY = 1024;
    private static final Event[] RING = new Event[CAPACITY];
    private static int writeIdx = 0;
    private static int totalEvents = 0;
    private static long fillStartNanos = 0;

    static { for (int i = 0; i < CAPACITY; i++) RING[i] = new Event(); }

    private TimelineLogger() {}

    /** Call once at the start of a fill. Resets the ring. */
    public static void startFill() {
        fillStartNanos = System.nanoTime();
        writeIdx = 0;
        totalEvents = 0;
    }

    /**
     * Record a timing sample. Only retained if the profiler is enabled
     * AND the sample is an outlier (> threshold µs).
     */
    public static void recordOutlier(String name, long nanos, long thresholdNanos) {
        if (!DfProfiler.isEnabled()) return;
        if (nanos < thresholdNanos) return;
        Event e = RING[writeIdx];
        e.relativeMs = (System.nanoTime() - fillStartNanos) / 1_000_000.0;
        e.name = name;
        e.nanos = nanos;
        writeIdx = (writeIdx + 1) % CAPACITY;
        totalEvents++;
    }

    /**
     * Dump the timeline of outliers to the logger. Shows when each outlier
     * happened relative to fill start, plus which DF and how long it took.
     */
    public static void dumpAndReset() {
        if (totalEvents == 0) return;
        int count = Math.min(totalEvents, CAPACITY);
        int start = totalEvents > CAPACITY ? writeIdx : 0;

        // Collect + sort by time.
        List<Event> all = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            all.add(RING[(start + i) % CAPACITY]);
        }
        all.sort(Comparator.comparingDouble((Event e) -> e.relativeMs));

        StringBuilder sb = new StringBuilder(2048);
        sb.append("\n========== DFC TIMELINE (outliers only, ").append(count);
        if (totalEvents > CAPACITY) sb.append(" of ").append(totalEvents);
        sb.append(" shown) ==========\n");
        sb.append(String.format("%-10s %-40s %10s%n", "t_ms", "DensityFunction", "duration"));
        sb.append("-".repeat(66)).append('\n');
        for (Event e : all) {
            String dur = formatNanos(e.nanos);
            sb.append(String.format("%-10.1f %-40s %10s%n",
                e.relativeMs, truncate(e.name, 40), dur));
        }
        sb.append("================================================================\n");
        String report = sb.toString();
        org.slf4j.LoggerFactory.getLogger("DfProfiler").info(report);
        writeToFile("timeline.txt", report);

        writeIdx = 0;
        totalEvents = 0;
    }

    private static void writeToFile(String filename, String content) {
        try {
            Path dir = Path.of("build");
            Files.createDirectories(dir);
            Path file = dir.resolve(filename);
            try (BufferedWriter w = Files.newBufferedWriter(file,
                    StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND)) {
                w.write("\n===== DFC timeline dump at " + Instant.now() + " =====\n");
                w.write(content);
            }
            org.slf4j.LoggerFactory.getLogger("DfProfiler")
                .info("[TimelineLogger] Full timeline written to: {}", file.toAbsolutePath());
        } catch (IOException e) {
            org.slf4j.LoggerFactory.getLogger("DfProfiler")
                .warn("[TimelineLogger] Could not write log file: {}", e.getMessage());
        }
    }

    private static String formatNanos(long nanos) {
        if (nanos >= 1_000_000) return String.format("%.2fms", nanos / 1_000_000.0);
        if (nanos >= 1_000)     return String.format("%.1fµs", nanos / 1_000.0);
        return nanos + "ns";
    }

    private static String truncate(String s, int max) {
        if (s == null) return "?";
        return s.length() <= max ? s : "…" + s.substring(s.length() - (max - 1));
    }

    private static final class Event {
        double relativeMs;
        String name;
        long nanos;
    }
}