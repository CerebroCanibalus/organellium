// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.telemetry;

import java.util.Locale;

/**
 * Measures server tick health: TPS (ticks per second) and MSPT (milliseconds per tick).
 *
 * <p>Pure logic — the caller drives {@link #beginTick()} / {@link #endTick()} from the
 * server tick loop. MSPT is measured per tick; TPS is derived from the elapsed wall-clock
 * time across a sliding window of ticks.</p>
 *
 * <p>Usage (single-threaded from the server thread):</p>
 * <pre>{@code
 * tickProfiler.beginTick();
 * ... server tick work ...
 * tickProfiler.endTick();
 * }</pre>
 */
public class TickProfiler {
    /** Ideal tick interval in milliseconds (20 TPS). */
    public static final double TICK_INTERVAL_MS = 1000.0 / 20.0;

    private final int windowSize;
    private final double[] tickDurationsMs;

    private int windowIndex;
    private int tickCount;
    private boolean inTick;

    private long tickStartNanos;
    private long windowStartNanos;

    public TickProfiler() {
        this(120);
    }

    /**
     * @param windowSize number of recent ticks retained for TPS averaging (default 120 = 6s @ 20 TPS)
     */
    public TickProfiler(int windowSize) {
        this.windowSize = windowSize;
        this.tickDurationsMs = new double[windowSize];
        this.windowStartNanos = System.nanoTime();
    }

    /** Marks the start of a server tick. Must be followed by {@link #endTick()}. */
    public void beginTick() {
        if (inTick) {
            throw new IllegalStateException("beginTick called while a tick is already in progress");
        }
        this.inTick = true;
        this.tickStartNanos = System.nanoTime();
    }

    /** Marks the end of the current server tick, recording MSPT and advancing the window. */
    public void endTick() {
        if (!inTick) {
            throw new IllegalStateException("endTick called without beginTick");
        }
        this.inTick = false;
        double durationMs = (System.nanoTime() - tickStartNanos) / 1_000_000.0;
        this.tickDurationsMs[windowIndex] = durationMs;
        this.windowIndex = (windowIndex + 1) % windowSize;
        this.tickCount++;
    }

    /** Number of ticks recorded so far since construction or {@link #reset()}. */
    public int tickCount() {
        return this.tickCount;
    }

    /** Average MSPT over the sliding window. */
    public double averageMsptMs() {
        int count = Math.min(tickCount, windowSize);
        if (count == 0) {
            return 0.0;
        }
        double sum = 0.0;
        for (int i = 0; i < count; i++) {
            sum += tickDurationsMs[i];
        }
        return sum / count;
    }

    /** Average TPS derived from wall-clock time across the window. */
    public double averageTps() {
        int count = Math.min(tickCount, windowSize);
        if (count == 0) {
            return 0.0;
        }
        long now = System.nanoTime();
        double elapsedMs = (now - windowStartNanos) / 1_000_000.0;
        if (elapsedMs <= 0.0) {
            return 20.0;
        }
        return (count * 1000.0) / elapsedMs;
    }

    /** Worst-case MSPT observed in the window (the spike the player feels). */
    public double worstMsptMs() {
        int count = Math.min(tickCount, windowSize);
        if (count == 0) {
            return 0.0;
        }
        double worst = 0.0;
        for (int i = 0; i < count; i++) {
            worst = Math.max(worst, tickDurationsMs[i]);
        }
        return worst;
    }

    /** Reset all state. */
    public void reset() {
        this.tickCount = 0;
        this.windowIndex = 0;
        this.windowStartNanos = System.nanoTime();
        java.util.Arrays.fill(tickDurationsMs, 0.0);
    }

    /** Human-readable summary. */
    public String report() {
        return String.format(Locale.ROOT,
                "TPS=%.1f avg MSPT=%.2fms worst MSPT=%.2fms ticks=%d",
                averageTps(), averageMsptMs(), worstMsptMs(), tickCount);
    }
}
