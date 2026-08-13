package team.visceral.organellium.impl.render.profiling;

import team.visceral.cytoplasm.profiling.MixinRuntimeSampler;
import team.visceral.cytoplasm.profiling.ThreadStackSampler;

/**
 * Mixin runtime attribution driver (F7).
 *
 * <p>Samples the render thread every N ms and attributes hot-path cost to mixin
 * handlers per mod via {@link MixinRuntimeSampler} (Cytoplasm). This answers the
 * question no startup transformer can: <em>which mods' injected handlers are burning
 * my frame time?</em> Example output: "the 12% of your tick is consumed by 47
 * handlers of mod X".</p>
 *
 * <p>Controlled via {@code /organellium profile mixins start|stop|status}.</p>
 */
// [DELTA] — F7: mixin runtime attribution (sampler de hilos + reporte).
public final class OrganelliumMixinProfiler {
    private static final OrganelliumMixinProfiler INSTANCE = new OrganelliumMixinProfiler();
    private static final long SAMPLE_INTERVAL_MS = 50;

    private final MixinRuntimeSampler sampler =
            new MixinRuntimeSampler("team.visceral.organellium");
    private ThreadStackSampler threadSampler;

    private OrganelliumMixinProfiler() {
    }

    public static OrganelliumMixinProfiler getInstance() {
        return INSTANCE;
    }

    /**
     * Starts sampling. The command runs on the client (render) thread, so
     * {@code Thread.currentThread()} is the thread we want to profile.
     */
    public synchronized void start() {
        if (isRunning()) {
            return;
        }
        this.threadSampler = new ThreadStackSampler(Thread.currentThread(), sampler, SAMPLE_INTERVAL_MS);
        this.threadSampler.start();
    }

    public synchronized String stop() {
        if (!isRunning()) {
            return "Mixin profiling is not running. Use /organellium profile mixins start first.";
        }
        threadSampler.stop();
        threadSampler = null;
        return sampler.report(15);
    }

    public synchronized boolean isRunning() {
        return threadSampler != null && threadSampler.isRunning();
    }

    public synchronized String status() {
        return "Mixin runtime attribution: " + (isRunning() ? "RUNNING" : "idle")
                + " | samples=" + sampler.totalSamples();
    }

    public synchronized void reset() {
        sampler.reset();
    }

    public MixinRuntimeSampler sampler() {
        return sampler;
    }
}
