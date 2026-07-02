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

        StringBuilder sb = new StringBuilder();
        sb.append("=== Organellium Render Profile ===\n");
        sb.append("Frames: ").append(this.frameCount);
        if (elapsedNanos > 0L) {
            sb.append(" | Wall time: ")
              .append(String.format("%.2f", elapsedNanos / 1_000_000_000.0))
              .append("s");
        }
        sb.append(" | GPU queries: ").append(this.gpuQueries != null && this.gpuQueries.isAvailable() ? "yes" : "no");
        sb.append('\n');

        appendPhaseSection(sb, "CPU Phases", this.phases, this.phaseCount);

        if (this.gpuPhaseCount > 0) {
            appendPhaseSection(sb, "GPU Phases", this.gpuPhases, this.gpuPhaseCount);
        }

        if (this.counterCount > 0) {
            Integer[] counterOrder = new Integer[this.counterCount];
            for (int i = 0; i < this.counterCount; i++) {
                counterOrder[i] = i;
            }
            Arrays.sort(counterOrder, (a, b) -> Long.compare(this.counters[b].total, this.counters[a].total));

            sb.append("\n-- Counters (sorted by total) --\n");
            for (int i = 0; i < this.counterCount; i++) {
                CounterStats s = this.counters[counterOrder[i]];
                long avg = s.count == 0 ? 0L : s.total / s.count;
                long min = s.min == Long.MAX_VALUE ? 0L : s.min;

                sb.append(String.format("%s: total=%d, avg=%d, min=%d, max=%d, samples=%d",
                        s.name, s.total, avg, min, s.max, s.count));
                sb.append('\n');
            }
        }

        return sb.toString();
    }

    private static void appendPhaseSection(StringBuilder sb, String title, PhaseStats[] statsArray, int count) {
        Integer[] order = new Integer[count];
        for (int i = 0; i < count; i++) {
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> Long.compare(statsArray[b].totalNanos, statsArray[a].totalNanos));

        sb.append("\n-- ").append(title).append(" (sorted by total) --\n");
        for (int i = 0; i < count; i++) {
            PhaseStats s = statsArray[order[i]];
            long totalMs = s.totalNanos / NANOS_TO_MILLIS;
            long avgUs = s.totalNanos / (s.count * NANOS_TO_MICROS);
            long minUs = s.minNanos / NANOS_TO_MICROS;
            long maxUs = s.maxNanos / NANOS_TO_MICROS;
            double perFrameMs = (s.totalNanos / (double) s.count) / NANOS_TO_MILLIS;

            sb.append(String.format("%s: %.2fms/frame, total=%dms, avg=%dus, min=%dus, max=%dus, calls=%d",
                    s.name, perFrameMs, totalMs, avgUs, minUs, maxUs, s.count));
            sb.append('\n');
        }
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
