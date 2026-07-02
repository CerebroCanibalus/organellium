package team.visceral.organellium.impl.cauce.budget;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import team.visceral.organellium.impl.Organellium;
import team.visceral.organellium.impl.cauce.CauceConfig;
import team.visceral.organellium.impl.cauce.metrics.ChunkLifecycleMetrics;
import team.visceral.organellium.impl.cauce.scheduler.CauceLane;
import team.visceral.organellium.impl.cauce.scheduler.CauceScheduler;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Adjusts Cauce runtime parameters based on live performance signals:
 * chunk build/upload latency, frame time trend, heap pressure, and lane saturation.
 *
 * <p>The controller runs on the render thread every tick. It is intentionally
 * conservative: it only <em>reduces</em> resources when under pressure, and
 * slowly <em>recovers</em> them when conditions improve. This avoids oscillation.</p>
 */
public final class CauceAdaptiveBudgetController {
    private static final Logger LOGGER = LogManager.getLogger("CauceAdaptiveBudget");

    private static final long UPDATE_INTERVAL_MS = 1000L;
    private static final long LOG_INTERVAL_MS = 5000L;

    // Latency thresholds for pressure classification. These use the p95 scheduled→built
    // latency, which reflects how long Cauce itself takes to mesh a chunk once submitted.
    // Values are deliberately aggressive so the system reacts before users notice stalls.
    // Chunk storms at high render distances can briefly spike these values — the EMA
    // smoothing prevents false positives from single outliers.
    private static final double LATENCY_HIGH_MS = 150.0;         // ≥150ms p95 = high pressure
    private static final double LATENCY_CRITICAL_MS = 500.0;     // ≥500ms = critical

    private static final int HEAP_HIGH_PERCENT = 85;
    private static final int HEAP_CRITICAL_PERCENT = 95;

    // Frame time relative to a 60 FPS baseline. Sustained frame time above the
    // 30 FPS floor indicates the renderer is struggling — throttle build work so the
    // frame can catch up.
    private static final double FRAME_TIME_HIGH_MS = 33.33;       // 30 FPS floor
    private static final double FRAME_TIME_CRITICAL_MS = 50.0;    // 20 FPS — deep trouble

    // Rejection rate: if >5% of recent submissions were rejected by backpressure,
    // the lane capacity is genuinely saturated and we should reduce the admission rate.
    private static final double REJECTION_RATE_HIGH = 0.05;
    private static final double REJECTION_RATE_CRITICAL = 0.15;

    // Smoothing constants
    private static final double FRAME_TIME_ALPHA = 0.1;
    private static final double LATENCY_ALPHA = 0.2;

    private final CauceScheduler scheduler;

    private final AtomicReference<Pressure> currentPressure = new AtomicReference<>(Pressure.NORMAL);

    private final AtomicInteger buildWorkers = new AtomicInteger(CauceConfig.workersFor(CauceLane.BUILD));
    private final AtomicInteger uploadWorkers = new AtomicInteger(CauceConfig.workersFor(CauceLane.UPLOAD));
    private final AtomicInteger prepareWorkers = new AtomicInteger(CauceConfig.workersFor(CauceLane.PREPARE));

    private final AtomicInteger maxPrefetchDistance = new AtomicInteger(CauceConfig.maxPrefetchDistance());

    // Force-recovery: if we have been in CRITICAL for longer than this without
    // frame-time or heap pressure, the latency EMA is slow to decay and keeps us
    // throttled unnecessarily. Force a step toward NORMAL.
    private static final long FORCED_RECOVERY_CRITICAL_MS = 10_000L;
    private static final double FORCED_RECOVERY_FRAME_TIME_MAX_MS = 25.0;  // 40+ FPS
    private static final int FORCED_RECOVERY_HEAP_MAX_PERCENT = 80;

    private final AtomicLong smoothedFrameTimeNanos = new AtomicLong();
    private final AtomicLong smoothedBuildLatencyNanos = new AtomicLong();

    private final AtomicLong lastUpdate = new AtomicLong(System.currentTimeMillis());
    private final AtomicLong lastLog = new AtomicLong(System.currentTimeMillis());
    private final AtomicLong enteredCriticalAt = new AtomicLong(Long.MAX_VALUE);

    private final MemoryMXBean memoryMXBean = ManagementFactory.getMemoryMXBean();

    public CauceAdaptiveBudgetController(CauceScheduler scheduler) {
        this.scheduler = scheduler;
    }

    /**
     * Called once per client tick. Feeds the latest frame time and lets the
     * controller rebalance resources.
     */
    public void tick(long frameTimeNanos) {
        if (!CauceConfig.enabled()) {
            return;
        }

        long now = System.currentTimeMillis();

        updateSmoothedFrameTime(frameTimeNanos);

        if (now - this.lastUpdate.get() < UPDATE_INTERVAL_MS) {
            return;
        }

        this.lastUpdate.set(now);

        Pressure pressure = evaluatePressure();

        // Track when we enter CRITICAL
        if (pressure == Pressure.CRITICAL) {
            this.enteredCriticalAt.compareAndSet(Long.MAX_VALUE, now);
        } else {
            this.enteredCriticalAt.set(Long.MAX_VALUE);
        }

        // Force recovery if stuck in CRITICAL too long despite healthy frame time & heap
        if (pressure == Pressure.CRITICAL && isStuckInCritical(now)) {
            pressure = Pressure.HIGH;
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("Forced recovery from CRITICAL after {}ms — frame time and heap are healthy, latency EMA is stale.",
                        now - this.enteredCriticalAt.get());
            }
        }

        this.currentPressure.set(pressure);
        applyPressureResponse(pressure);

        if (now - this.lastLog.get() >= LOG_INTERVAL_MS) {
            this.lastLog.set(now);
            logState(pressure);
        }
    }

    public Pressure currentPressure() {
        return this.currentPressure.get();
    }

    public int buildWorkers() {
        return this.buildWorkers.get();
    }

    public int uploadWorkers() {
        return this.uploadWorkers.get();
    }

    public int prepareWorkers() {
        return this.prepareWorkers.get();
    }

    public int maxPrefetchDistance() {
        return this.maxPrefetchDistance.get();
    }

    /**
     * Returns {@code true} if we have been stuck in CRITICAL pressure for longer than
     * {@link #FORCED_RECOVERY_CRITICAL_MS} while frame time and heap are both healthy.
     * This prevents the smoothed latency EMA from keeping the system throttled after the
     * chunk storm that caused the spike has passed.
     */
    private boolean isStuckInCritical(long now) {
        long entered = this.enteredCriticalAt.get();
        if (entered == Long.MAX_VALUE || now - entered < FORCED_RECOVERY_CRITICAL_MS) {
            return false;
        }

        double frameTimeMs = TimeUnit.NANOSECONDS.toMillis(this.smoothedFrameTimeNanos.get());
        if (frameTimeMs > FORCED_RECOVERY_FRAME_TIME_MAX_MS) {
            return false;  // genuinely struggling
        }

        int heapPct = heapUsedPercent();
        if (heapPct > FORCED_RECOVERY_HEAP_MAX_PERCENT) {
            return false;  // genuinely under memory pressure
        }

        return true;
    }

    private Pressure evaluatePressure() {
        int heapUsedPercent = heapUsedPercent();
        double buildLatencyMs = getSmoothedBuildLatencyMs();

        boolean latencyCritical = buildLatencyMs > LATENCY_CRITICAL_MS;
        boolean latencyHigh = buildLatencyMs > LATENCY_HIGH_MS;
        boolean heapCritical = heapUsedPercent >= HEAP_CRITICAL_PERCENT;
        boolean heapHigh = heapUsedPercent >= HEAP_HIGH_PERCENT;

        if (latencyCritical || heapCritical) {
            return Pressure.CRITICAL;
        }

        if (latencyHigh || heapHigh) {
            return Pressure.HIGH;
        }

        // Frame time signals
        double frameTimeMs = TimeUnit.NANOSECONDS.toMillis(this.smoothedFrameTimeNanos.get());
        if (frameTimeMs > FRAME_TIME_CRITICAL_MS) {
            return Pressure.CRITICAL;
        }
        if (frameTimeMs > FRAME_TIME_HIGH_MS) {
            return Pressure.HIGH;
        }

        // Rejection rate: if the BUILD lane is rejecting work, it's saturated
        var buildMetrics = this.scheduler.metrics(CauceLane.BUILD);
        double rejectionRatio = buildMetrics.submitted() > 0
                ? (double) buildMetrics.rejected() / buildMetrics.submitted()
                : 0.0;
        if (rejectionRatio > REJECTION_RATE_CRITICAL) {
            return Pressure.CRITICAL;
        }
        if (rejectionRatio > REJECTION_RATE_HIGH) {
            return Pressure.HIGH;
        }

        return Pressure.NORMAL;
    }

    private void applyPressureResponse(Pressure pressure) {
        int build = this.buildWorkers.get();
        int upload = this.uploadWorkers.get();
        int prepare = this.prepareWorkers.get();
        int prefetch = this.maxPrefetchDistance.get();

        switch (pressure) {
            case CRITICAL -> {
                build = Math.max(1, build - 1);
                upload = 1;
                prepare = Math.max(1, prepare - 1);
                prefetch = Math.max(0, prefetch - 1);
            }
            case HIGH -> {
                build = Math.max(2, build - 1);
                upload = Math.max(1, upload);
                prepare = Math.max(1, prepare);
                prefetch = Math.max(1, prefetch - 1);
            }
            case NORMAL -> {
                // Slowly recover toward configured defaults
                int targetBuild = CauceConfig.workersFor(CauceLane.BUILD);
                int targetUpload = CauceConfig.workersFor(CauceLane.UPLOAD);
                int targetPrepare = CauceConfig.workersFor(CauceLane.PREPARE);
                int targetPrefetch = CauceConfig.maxPrefetchDistance();

                build = approach(build, targetBuild, 1);
                upload = approach(upload, targetUpload, 1);
                prepare = approach(prepare, targetPrepare, 1);
                prefetch = approach(prefetch, targetPrefetch, 1);
            }
        }

        this.buildWorkers.set(build);
        this.uploadWorkers.set(upload);
        this.prepareWorkers.set(prepare);
        this.maxPrefetchDistance.set(prefetch);

        this.scheduler.setWorkers(CauceLane.BUILD, build);
        this.scheduler.setWorkers(CauceLane.UPLOAD, upload);
        this.scheduler.setWorkers(CauceLane.PREPARE, prepare);
    }

    private static int approach(int current, int target, int step) {
        if (current < target) {
            return Math.min(target, current + step);
        } else if (current > target) {
            return Math.max(target, current - step);
        }
        return current;
    }

    private int heapUsedPercent() {
        var heap = this.memoryMXBean.getHeapMemoryUsage();
        long used = heap.getUsed();
        long max = heap.getMax();

        if (max <= 0) {
            return 0;
        }

        return (int) ((used * 100L) / max);
    }

    private void updateSmoothedFrameTime(long frameTimeNanos) {
        long current = this.smoothedFrameTimeNanos.get();

        if (current == 0) {
            this.smoothedFrameTimeNanos.set(frameTimeNanos);
            return;
        }

        long smoothed = (long) (FRAME_TIME_ALPHA * frameTimeNanos + (1.0 - FRAME_TIME_ALPHA) * current);
        this.smoothedFrameTimeNanos.set(smoothed);
    }

    private double getSmoothedBuildLatencyMs() {
        // Derive from lifecycle metrics if available; otherwise keep previous estimate
        // We ask the metrics system for the latest p95 scheduled->built latency.
        double latest = ChunkLifecycleMetrics.getInstance().latestScheduledToBuiltP95Ms();

        long current = this.smoothedBuildLatencyNanos.get();
        long latestNanos = (long) (latest * 1_000_000.0);

        if (current == 0) {
            this.smoothedBuildLatencyNanos.set(latestNanos);
            return latest;
        }

        if (latestNanos > 0) {
            long smoothed = (long) (LATENCY_ALPHA * latestNanos + (1.0 - LATENCY_ALPHA) * current);
            this.smoothedBuildLatencyNanos.set(smoothed);
            return TimeUnit.NANOSECONDS.toMillis(smoothed);
        }

        return TimeUnit.NANOSECONDS.toMillis(current);
    }

    private void logState(Pressure pressure) {
        LOGGER.info("Cauce budget state: pressure={} buildWorkers={} (pool={}) uploadWorkers={} (pool={}) prepareWorkers={} (pool={}) prefetchDistance={} heapUsed={}% frameTime={}ms",
                pressure,
                this.buildWorkers.get(),
                this.scheduler.workers(CauceLane.BUILD),
                this.uploadWorkers.get(),
                this.scheduler.workers(CauceLane.UPLOAD),
                this.prepareWorkers.get(),
                this.scheduler.workers(CauceLane.PREPARE),
                this.maxPrefetchDistance.get(),
                heapUsedPercent(),
                TimeUnit.NANOSECONDS.toMillis(this.smoothedFrameTimeNanos.get()));
    }

    public enum Pressure {
        NORMAL,
        HIGH,
        CRITICAL
    }
}
