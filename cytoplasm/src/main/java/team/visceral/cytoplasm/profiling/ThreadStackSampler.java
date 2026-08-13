package team.visceral.cytoplasm.profiling;

/**
 * Samples stack traces from a target thread at a fixed interval and feeds them into a
 * {@link MixinRuntimeSampler}.
 *
 * <p>Async-profiler style: a background daemon thread wakes every {@code intervalMs},
 * captures {@link Thread#getStackTrace()} of the target thread, and lets the sampler
 * attribute handler frames to mods. This is the runtime half of mixin attribution —
 * startup transformers measure <em>transformation</em> cost; this measures the
 * <em>hot path</em> cost of injected handlers.</p>
 *
 * <p>Pure Java: no Minecraft/NeoForge dependency. The caller decides which thread to
 * sample (render thread, server thread) and when to start/stop.</p>
 */
// [DELTA] — Cytoplasm: sampler de hilos para mixin runtime attribution (F7).
public class ThreadStackSampler {

    private final Thread target;
    private final MixinRuntimeSampler sampler;
    private final long intervalMs;

    private volatile boolean running;
    private Thread samplerThread;

    public ThreadStackSampler(Thread target, MixinRuntimeSampler sampler, long intervalMs) {
        this.target = target;
        this.sampler = sampler;
        this.intervalMs = intervalMs;
    }

    /** Starts the background sampling thread. No-op if already running. */
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        samplerThread = new Thread(this::runLoop, "organellium-mixin-sampler");
        samplerThread.setDaemon(true);
        samplerThread.start();
    }

    /** Stops the background sampling thread and waits briefly for it to exit. */
    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        if (samplerThread != null) {
            try {
                samplerThread.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public boolean isRunning() {
        return running;
    }

    private void runLoop() {
        while (running) {
            long start = System.nanoTime();
            try {
                // Sample the target thread's current stack (works cross-thread via JVMTI).
                StackTraceElement[] stack = target.getStackTrace();
                String[] frames = new String[stack.length];
                for (int i = 0; i < stack.length; i++) {
                    frames[i] = stack[i].getClassName() + "." + stack[i].getMethodName();
                }
                sampler.consumeSample(frames);
            } catch (Throwable ignored) {
                // Thread may die mid-sample; the next tick retries.
            }

            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            long sleepMs = Math.max(1, intervalMs - elapsedMs);
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
