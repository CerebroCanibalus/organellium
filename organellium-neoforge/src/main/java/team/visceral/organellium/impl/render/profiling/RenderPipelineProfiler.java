package team.visceral.organellium.impl.render.profiling;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import team.visceral.organellium.impl.Organellium;

import java.util.Arrays;

/**
 * Lightweight, allocation-free profiler for the chunk rendering pipeline.
 *
 * <p>Can run in two modes:
 * <ul>
 *   <li><b>Auto</b>: enabled with {@code -Dorganellium.render.profiling=true}. Prints a summary to the
 *       log every {@code organellium.render.profiling.intervalMs} milliseconds.</li>
 *   <li><b>Manual</b>: controlled with the {@code /organellium profile start|stop} command. Captures data
 *       silently and emits a detailed report to chat and log when stopped.</li>
 * </ul>
 * </p>
 *
 * <p>Supports both CPU timing ({@link System#nanoTime()}) and GPU timing ({@code GL_TIMESTAMP}
 * queries). GPU timing requires OpenGL 3.3+ and is disabled automatically if queries are unavailable.</p>
 */
// [DELTA] — Módulo Profiling: profiler del pipeline de render por fase.
// Mide tiempos de cada fase del frame (chunk, entidades, partículas, post),
// calcula % del frame y expone el resumen ejecutivo vía /organellium profile.
public class RenderPipelineProfiler {
    private static final boolean PROFILING_PROPERTY = Boolean.getBoolean("organellium.render.profiling");
    private static final long AUTO_LOG_INTERVAL_MS = Long.parseLong(
            System.getProperty("organellium.render.profiling.intervalMs", "5000"));

    private static final RenderPipelineProfiler INSTANCE = new RenderPipelineProfiler();

    private static final int MAX_PHASES = 64;
    private static final int MAX_COUNTERS = 64;
    private static final long NANOS_TO_MILLIS = 1_000_000L;
    private static final long NANOS_TO_MICROS = 1_000L;

    public enum Mode {
        OFF, AUTO, MANUAL
    }

    private volatile Mode mode = PROFILING_PROPERTY ? Mode.AUTO : Mode.OFF;
    private volatile boolean lightDebug = false;

    private final PhaseStats[] phases = new PhaseStats[MAX_PHASES];
    private final PhaseStats[] gpuPhases = new PhaseStats[MAX_PHASES];
    private final CounterStats[] counters = new CounterStats[MAX_COUNTERS];
    private int phaseCount;
    private int gpuPhaseCount;
    private int counterCount;

    private long frameCount;
    private long autoLogLastTime = System.currentTimeMillis();
    private long manualStartTime;
    private long manualEndTime;

    private GpuQueryRing gpuQueries;
    private final IntArrayList activeGpuQueries = new IntArrayList(8);

    private RenderPipelineProfiler() {
        for (int i = 0; i < MAX_PHASES; i++) {
            this.phases[i] = new PhaseStats();
            this.gpuPhases[i] = new PhaseStats();
        }
        for (int i = 0; i < MAX_COUNTERS; i++) {
            this.counters[i] = new CounterStats();
        }
    }

    /**
     * Lazily initializes the GPU query ring. This must NOT happen during class initialization,
     * because some drivers crash if {@code glGenQueries} is called before the GL context is fully
     * ready for queries.
     */
    private GpuQueryRing ensureGpuQueries() {
        if (this.gpuQueries == null) {
            this.gpuQueries = new GpuQueryRing();
        }

        return this.gpuQueries;
    }

    public static RenderPipelineProfiler getInstance() {
        return INSTANCE;
    }

    public Mode getMode() {
        return this.mode;
    }

    public boolean isEnabled() {
        return this.mode != Mode.OFF;
    }

    public boolean isManualMode() {
        return this.mode == Mode.MANUAL;
    }

    /**
     * Toggles the lightmap debug visualization. When enabled, chunk shaders are recompiled
     * with {@code USE_LIGHTMAP_DEBUG} and diagnostic information is logged once per variant.
     */
    public void setLightDebug(boolean enabled) {
        this.lightDebug = enabled;
        Organellium.logger().info("[RenderPipelineProfiler] Lightmap debug visualization: {}", enabled ? "ON" : "OFF");
    }

    public boolean isLightDebug() {
        return this.lightDebug;
    }

    public boolean toggleLightDebug() {
        setLightDebug(!this.lightDebug);
        return this.lightDebug;
    }

    /**
     * Starts a manual profiling session. Resets any previous data and suppresses auto-logging.
     */
    public void startProfiling() {
        this.mode = Mode.MANUAL;
        reset();
        this.manualStartTime = System.nanoTime();
        this.manualEndTime = 0L;
        GpuQueryRing ring = ensureGpuQueries();
        Organellium.logger().info("[RenderPipelineProfiler] Manual profiling started. GPU queries available: {}", ring.isAvailable());
    }

    /**
     * Stops a manual profiling session, logs the report, and disables further capture.
     *
     * @return the captured report, or {@code null} if profiling was not running in manual mode
     */
    public String stopProfiling() {
        if (this.mode != Mode.MANUAL) {
            return null;
        }

        // End any active GPU queries before stopping.
        while (!this.activeGpuQueries.isEmpty() && this.gpuQueries != null) {
            this.gpuQueries.end(this.activeGpuQueries.removeInt(this.activeGpuQueries.size() - 1));
        }

        this.manualEndTime = System.nanoTime();
        String report = buildReport();
        this.mode = Mode.OFF;
        Organellium.logger().info("[RenderPipelineProfiler] Manual profiling stopped.\n{}", report);
        reset();
        return report;
    }

    /**
     * Marks the start of a new frame. Should be called once per render frame.
     */
    public void beginFrame() {
        if (this.mode == Mode.OFF) {
            return;
        }

        GpuQueryRing ring = ensureGpuQueries();

        // End active queries if the previous frame forgot to close them.
        while (!this.activeGpuQueries.isEmpty()) {
            ring.end(this.activeGpuQueries.removeInt(this.activeGpuQueries.size() - 1));
        }

        ring.nextFrame();
        drainGpuQueries();

        this.frameCount++;
        maybeAutoLog();
    }

    /**
     * Starts measuring a CPU phase and returns a token that must be passed to {@link #end}.
     */
    public long start(String phase) {
        if (this.mode == Mode.OFF) {
            return 0L;
        }

        return System.nanoTime();
    }

    /**
     * Ends measuring a CPU phase started with {@link #start}.
     */
    public void end(long startToken, String phase) {
        if (this.mode == Mode.OFF || startToken == 0L) {
            return;
        }

        long duration = System.nanoTime() - startToken;
        PhaseStats stats = phaseByName(phase);
        accumulate(stats, duration);

        maybeAutoLog();
    }

    /**
     * Records a pre-computed duration for a CPU phase.
     */
    public void recordDuration(String phase, long durationNanos) {
        if (this.mode == Mode.OFF) {
            return;
        }

        PhaseStats stats = phaseByName(phase);
        accumulate(stats, durationNanos);

        maybeAutoLog();
    }

    /**
     * Starts a GPU timing query for a phase. Multiple GPU phases can be active at once (nested or
     * overlapping) because the underlying ring uses {@code GL_TIMESTAMP} queries.
     */
    public void startGpu(String phase) {
        if (this.mode == Mode.OFF) {
            return;
        }

        int handle = ensureGpuQueries().start(phase);
        if (handle >= 0) {
            this.activeGpuQueries.add(handle);
        }
    }

    /**
     * Ends the most recently started GPU timing query.
     */
    public void endGpu() {
        if (this.mode == Mode.OFF) {
            return;
        }

        if (this.activeGpuQueries.isEmpty() || this.gpuQueries == null) {
            return;
        }

        int handle = this.activeGpuQueries.removeInt(this.activeGpuQueries.size() - 1);
        this.gpuQueries.end(handle);
        drainGpuQueries();
    }

    /**
     * Records a scalar counter value (e.g. number of draw calls, visible regions, uploaded chunks).
     */
    public void recordCounter(String name, long value) {
        if (this.mode == Mode.OFF) {
            return;
        }

        CounterStats stats = counterByName(name);

        stats.total += value;
        stats.count++;
        if (value < stats.min) {
            stats.min = value;
        }
        if (value > stats.max) {
            stats.max = value;
        }
    }

    /**
     * Builds a formatted report of the captured data without resetting it.
     * The report is organized for quick bottleneck identification:
     * 1. Summary header (avg FPS, wall time, frames)
     * 2. Phases sorted by avg ms/frame (most expensive first) with % of frame time
     * 3. Counters (avg/min/max per frame)
     * 4. GPU phases if available
     */
    public String buildReport() {
        if (this.frameCount == 0) {
            return "[RenderPipelineProfiler] No frames captured yet.";
        }

        long elapsedNanos;
        if (this.manualEndTime > 0L) {
            elapsedNanos = this.manualEndTime - this.manualStartTime;
        } else if (this.mode == Mode.MANUAL) {
            elapsedNanos = System.nanoTime() - this.manualStartTime;
        } else {
            elapsedNanos = 0L;
        }

        // Compute total per-frame time from all CPU phases
        double totalFrameTimeMs = 0.0;
        for (int i = 0; i < this.phaseCount; i++) {
            totalFrameTimeMs += (this.phases[i].totalNanos / (double) this.phases[i].count) / NANOS_TO_MILLIS;
        }

        double avgFps = totalFrameTimeMs > 0.0 ? 1000.0 / totalFrameTimeMs : 0.0;

        StringBuilder sb = new StringBuilder();
        sb.append("=== Organellium Render Profile ===\n");
        sb.append(String.format("Frames: %d  |  Avg frame: %.2fms (%.0f FPS)  |  GPU: %s",
                this.frameCount, totalFrameTimeMs, avgFps,
                this.gpuQueries != null && this.gpuQueries.isAvailable() ? "yes" : "no"));
        if (elapsedNanos > 0L) {
            sb.append(String.format("  |  Wall: %.1fs", elapsedNanos / 1_000_000_000.0));
        }
        sb.append('\n');

        // Sort phases by avg ms/frame descending (most expensive first)
        Integer[] order = new Integer[this.phaseCount];
        for (int i = 0; i < this.phaseCount; i++) {
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> {
            double avgA = (this.phases[a].totalNanos / (double) this.phases[a].count);
            double avgB = (this.phases[b].totalNanos / (double) this.phases[b].count);
            return Double.compare(avgB, avgA);
        });

        sb.append("\n-- CPU Phases (by cost) --\n");
        boolean foundBottleneck = false;
        for (int i = 0; i < this.phaseCount; i++) {
            PhaseStats s = this.phases[order[i]];
            double avgNs = s.totalNanos / (double) s.count;
            double avgMs = avgNs / NANOS_TO_MILLIS;
            double pct = totalFrameTimeMs > 0.0 ? (avgMs / totalFrameTimeMs) * 100.0 : 0.0;
            long minUs = s.minNanos / NANOS_TO_MICROS;
            long maxUs = s.maxNanos / NANOS_TO_MICROS;

            // Mark bottlenecks (>20% of frame time)
            String marker = "";
            if (pct > 20.0 && !foundBottleneck) {
                marker = "  ← BOTTLENECK";
                foundBottleneck = true;
            } else if (pct > 20.0) {
                marker = "  ← BOTTLENECK #2";
            }

            sb.append(String.format("  %-40s %7.2fms %5.1f%%  [min=%5dus max=%5dus calls=%d]%s\n",
                    s.name, avgMs, pct, minUs, maxUs, s.count, marker));
        }

        // GPU phases
        if (this.gpuPhaseCount > 0) {
            Integer[] gpuOrder = new Integer[this.gpuPhaseCount];
            for (int i = 0; i < this.gpuPhaseCount; i++) {
                gpuOrder[i] = i;
            }
            Arrays.sort(gpuOrder, (a, b) -> Long.compare(this.gpuPhases[b].totalNanos, this.gpuPhases[a].totalNanos));

            sb.append("\n-- GPU Phases (by total time) --\n");
            for (int i = 0; i < this.gpuPhaseCount; i++) {
                PhaseStats s = this.gpuPhases[gpuOrder[i]];
                long totalMs = s.totalNanos / NANOS_TO_MILLIS;
                double avgMs = (s.totalNanos / (double) s.count) / NANOS_TO_MILLIS;
                long minUs = s.minNanos / NANOS_TO_MICROS;
                long maxUs = s.maxNanos / NANOS_TO_MICROS;

                sb.append(String.format("  %-40s %7.2fms  total=%dms min=%5dus max=%5dus calls=%d\n",
                        s.name, avgMs, totalMs, minUs, maxUs, s.count));
            }
        }

        // Counters
        if (this.counterCount > 0) {
            Integer[] counterOrder = new Integer[this.counterCount];
            for (int i = 0; i < this.counterCount; i++) {
                counterOrder[i] = i;
            }
            Arrays.sort(counterOrder, (a, b) -> Long.compare(this.counters[b].total, this.counters[a].total));

            sb.append("\n-- Counters (avg/frame) --\n");
            for (int i = 0; i < this.counterCount; i++) {
                CounterStats s = this.counters[counterOrder[i]];
                long avg = s.count == 0 ? 0L : s.total / s.count;
                long min = s.min == Long.MAX_VALUE ? 0L : s.min;
                long max = s.max;

                sb.append(String.format("  %-40s avg=%6d  min=%6d  max=%6d  samples=%d\n",
                        s.name, avg, min, max, s.count));
            }
        }

        return sb.toString();
    }

    @Deprecated
    private static void appendPhaseSection(StringBuilder sb, String title, PhaseStats[] statsArray, int count) {
        // Replaced by inline computation in buildReport()
    }

    public long getFrameCount() {
        return this.frameCount;
    }

    public void reset() {
        this.phaseCount = 0;
        this.gpuPhaseCount = 0;
        this.counterCount = 0;
        this.frameCount = 0;
        this.autoLogLastTime = System.currentTimeMillis();
        this.manualStartTime = 0L;
        this.manualEndTime = 0L;
        this.activeGpuQueries.clear();

        for (PhaseStats s : this.phases) {
            s.reset();
        }
        for (PhaseStats s : this.gpuPhases) {
            s.reset();
        }
        for (CounterStats s : this.counters) {
            s.reset();
        }
    }

    private int indexOfPhase(String phase) {
        for (int i = 0; i < this.phaseCount; i++) {
            if (this.phases[i].name.equals(phase)) {
                return i;
            }
        }
        return -1;
    }

    private PhaseStats phaseByName(String phase) {
        int index = indexOfPhase(phase);
        if (index >= 0) {
            return this.phases[index];
        }

        if (this.phaseCount >= MAX_PHASES) {
            throw new IllegalStateException("Too many profiler phases: " + phase);
        }

        PhaseStats stats = this.phases[this.phaseCount++];
        stats.name = phase;
        return stats;
    }

    private PhaseStats gpuPhaseByName(String phase) {
        for (int i = 0; i < this.gpuPhaseCount; i++) {
            if (this.gpuPhases[i].name.equals(phase)) {
                return this.gpuPhases[i];
            }
        }

        if (this.gpuPhaseCount >= MAX_PHASES) {
            throw new IllegalStateException("Too many GPU profiler phases: " + phase);
        }

        PhaseStats stats = this.gpuPhases[this.gpuPhaseCount++];
        stats.name = phase;
        return stats;
    }

    private int indexOfCounter(String name) {
        for (int i = 0; i < this.counterCount; i++) {
            if (this.counters[i].name.equals(name)) {
                return i;
            }
        }
        return -1;
    }

    private CounterStats counterByName(String name) {
        int index = indexOfCounter(name);
        if (index >= 0) {
            return this.counters[index];
        }

        if (this.counterCount >= MAX_COUNTERS) {
            throw new IllegalStateException("Too many profiler counters: " + name);
        }

        CounterStats stats = this.counters[this.counterCount++];
        stats.name = name;
        return stats;
    }

    private void accumulate(PhaseStats stats, long durationNanos) {
        stats.totalNanos += durationNanos;
        stats.count++;
        if (durationNanos < stats.minNanos) {
            stats.minNanos = durationNanos;
        }
        if (durationNanos > stats.maxNanos) {
            stats.maxNanos = durationNanos;
        }
    }

    private void drainGpuQueries() {
        if (this.gpuQueries == null || !this.gpuQueries.isAvailable()) {
            return;
        }

        GpuQueryRing.GpuTimeSample sample;
        while ((sample = this.gpuQueries.collectReadyQueries()) != null) {
            PhaseStats stats = gpuPhaseByName(sample.phase());
            accumulate(stats, sample.nanos());
        }
    }

    private void maybeAutoLog() {
        if (this.mode != Mode.AUTO) {
            return;
        }

        long now = System.currentTimeMillis();
        if (now - this.autoLogLastTime < AUTO_LOG_INTERVAL_MS) {
            return;
        }

        this.autoLogLastTime = now;

        if (this.frameCount == 0) {
            reset();
            return;
        }

        Organellium.logger().info("[RenderPipelineProfiler] Auto summary over {} frames:\n{}",
                this.frameCount, buildReport());
        reset();
    }

    private static class PhaseStats {
        String name;
        long totalNanos;
        long count;
        long minNanos = Long.MAX_VALUE;
        long maxNanos;

        void reset() {
            this.name = null;
            this.totalNanos = 0L;
            this.count = 0L;
            this.minNanos = Long.MAX_VALUE;
            this.maxNanos = 0L;
        }
    }

    private static class CounterStats {
        String name;
        long total;
        long count;
        long min = Long.MAX_VALUE;
        long max;

        void reset() {
            this.name = null;
            this.total = 0L;
            this.count = 0L;
            this.min = Long.MAX_VALUE;
            this.max = 0L;
        }
    }
}
