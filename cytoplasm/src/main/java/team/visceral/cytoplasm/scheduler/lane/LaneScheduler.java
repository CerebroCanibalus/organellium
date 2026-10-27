// [DELTA] Organellium (2026-09-18) - Module: cytoplasm
// ADR 0006 — heterogeneous (CPU+GPU) lane-aware step scheduler core.
package team.visceral.cytoplasm.scheduler.lane;

import team.visceral.cytoplasm.scheduler.executor.AsyncTask;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * ADR 0006 — core del scheduler heterogeneo CPU+GPU.
 *
 * <p>Modela el chunk system como un DAG de {@link Step}s. Cuando las
 * dependencias de un step se cumplen, el scheduler lo despacha a su lane:
 * los steps CPU van al {@code cpuExecutor}; los steps con
 * {@link GpuSuitability} != {@code NEVER} van a la {@link GpuLane}
 * <b>asincronicamente</b> (el worker CPU nunca se bloquea esperando GPU).</p>
 *
 * <p>Es puro Java (sin Minecraft) — testeable con JUnit. El host decide que
 * executor usar por lane y como batchear en GPU.</p>
 *
 * <p><b>Reglas de la lane GPU</b>:</p>
 * <ul>
 *   <li>Solo se usa si {@code gpuSuitability != NEVER}, hay {@code gpuWork} y
 *       {@link GpuLane#isAvailable()} es true.</li>
 *   <li>Si el GPU falla (sync throw o future exceptional) cae a CPU
 *       ({@link #gpuFallbacks}).</li>
 *   <li>Nunca bloquea: los dependientes se despachan desde el callback de
 *       completado, en el hilo que complete el future.</li>
 * </ul>
 *
 * <p><b>Thread-safety</b>: el estado del DAG se muta bajo un monitor; el
 * despacho usa un guard de reentrada para que completados sincronicos no
 * disparen recursion infinita (se re-despacha en el loop).</p>
 */
public final class LaneScheduler {

    /** Que tan apto es un step para la lane GPU. */
    public enum GpuSuitability {
        /** Nunca GPU (ej. FEATURES: escribe a vecinos). */
        NEVER,
        /** GPU si esta disponible; si no, CPU. */
        OPTIONAL,
        /** Preferir GPU (kernel bit-exacto verificado). */
        PREFERRED
    }

    /** Un nodo del DAG. */
    public static final class Step {
        private final Object key;
        private final AsyncTask.Lane lane;
        private final GpuSuitability gpu;
        private final int priority;
        private final List<Object> deps;
        private final Runnable cpuWork;
        private final Supplier<CompletableFuture<Void>> asyncCpuWork;
        private final Supplier<CompletableFuture<Void>> gpuWork;
        private final Runnable onComplete;

        private Step(Builder b) {
            this.key = b.key;
            this.lane = b.lane;
            this.gpu = b.gpu;
            this.priority = b.priority;
            this.deps = List.copyOf(b.deps);
            this.cpuWork = b.cpuWork;
            this.asyncCpuWork = b.asyncCpuWork;
            this.gpuWork = b.gpuWork;
            this.onComplete = b.onComplete;
        }

        public Object key() {
            return key;
        }

        public AsyncTask.Lane lane() {
            return lane;
        }

        public GpuSuitability gpu() {
            return gpu;
        }

        public int priority() {
            return priority;
        }

        public List<Object> deps() {
            return deps;
        }

        public static Builder of(Object key) {
            return new Builder(key);
        }
    }

    /** Builder de {@link Step} con defaults sensatos. */
    public static final class Builder {
        private final Object key;
        private AsyncTask.Lane lane = AsyncTask.Lane.BUILD;
        private GpuSuitability gpu = GpuSuitability.NEVER;
        private int priority = 0;
        private List<Object> deps = new ArrayList<>();
        private Runnable cpuWork = () -> {
        };
        private Supplier<CompletableFuture<Void>> asyncCpuWork;
        private Supplier<CompletableFuture<Void>> gpuWork;
        private Runnable onComplete;

        private Builder(Object key) {
            this.key = key;
        }

        public Builder lane(AsyncTask.Lane lane) {
            this.lane = lane;
            return this;
        }

        public Builder gpu(GpuSuitability gpu) {
            this.gpu = gpu;
            return this;
        }

        public Builder priority(int priority) {
            this.priority = priority;
            return this;
        }

        public Builder dependsOn(Object... keys) {
            for (Object k : keys) {
                this.deps.add(k);
            }
            return this;
        }

        public Builder cpuWork(Runnable cpuWork) {
            this.cpuWork = cpuWork;
            return this;
        }

        /**
         * CPU work ASINCRONO: el supplier arranca el trabajo y devuelve su future.
         * El worker CPU no se bloquea esperandolo; los dependientes se despachan
         * al completarse el future. Es el modo que necesitan los steps vanilla
         * (`ChunkStep.apply` devuelve {@code CompletableFuture}).
         */
        public Builder asyncCpuWork(Supplier<CompletableFuture<Void>> asyncCpuWork) {
            this.asyncCpuWork = asyncCpuWork;
            return this;
        }

        /** Callback al completar el step (en el hilo que lo completa). */
        public Builder onComplete(Runnable onComplete) {
            this.onComplete = onComplete;
            return this;
        }

        public Builder gpuWork(Supplier<CompletableFuture<Void>> gpuWork) {
            this.gpuWork = gpuWork;
            return this;
        }

        public Step build() {
            return new Step(this);
        }
    }

    private final Executor defaultExecutor;
    private final Map<AsyncTask.Lane, Executor> laneExecutors;
    private final GpuLane gpuLane; // nullable -> no GPU lane

    private final Map<Object, Step> steps = new HashMap<>();
    private final Set<Object> done = new HashSet<>();
    private final Set<Object> inFlight = new HashSet<>();
    private boolean dispatching;

    private final AtomicLong cpuDispatched = new AtomicLong();
    private final AtomicLong gpuDispatched = new AtomicLong();
    private final AtomicLong gpuFallbacks = new AtomicLong();

    public LaneScheduler(Executor cpuExecutor, GpuLane gpuLane) {
        this(cpuExecutor, Map.of(), gpuLane);
    }

    /**
     * ADR 0006 paso 1.2b — executor POR LANE. Permite serializar una lane (ej.
     * FEATURES, que escribe a vecinos) en un executor de un solo hilo mientras
     * el resto corre en el pool paralelo. Lanes sin override usan
     * {@code defaultExecutor}.
     */
    public LaneScheduler(Executor defaultExecutor, Map<AsyncTask.Lane, Executor> laneExecutors,
                         GpuLane gpuLane) {
        this.defaultExecutor = defaultExecutor;
        this.laneExecutors = Map.copyOf(laneExecutors);
        this.gpuLane = gpuLane;
    }

    private Executor executorFor(AsyncTask.Lane lane) {
        return laneExecutors.getOrDefault(lane, defaultExecutor);
    }

    /** Registra (o reemplaza) un step. No lo despacha hasta llamar a {@link #schedule()}. */
    public synchronized void add(Step step) {
        steps.put(step.key(), step);
    }

    /** Cuantos steps hay registrados. */
    public synchronized int size() {
        return steps.size();
    }

    public synchronized boolean isDone(Object key) {
        return done.contains(key);
    }

    /** True si TODOS los steps registrados estan completos. */
    public synchronized boolean allDone() {
        return done.size() >= steps.size();
    }

    /** Steps registrados que aun no completaron. */
    public synchronized int pendingCount() {
        return steps.size() - done.size();
    }

    public long cpuDispatched() {
        return cpuDispatched.get();
    }

    public long gpuDispatched() {
        return gpuDispatched.get();
    }

    public long gpuFallbacks() {
        return gpuFallbacks.get();
    }

    /** Limpia todo (world unload / disable). */
    public synchronized void clear() {
        steps.clear();
        done.clear();
        inFlight.clear();
    }

    /**
     * Despacha todos los steps listos (dependencias cumplidas, no completados,
     * no en vuelo), en orden de prioridad descendente. Re-entrante: si un
     * completado sincronico vuelve a llamar, se re-despacha en el loop.
     */
    public void schedule() {
        synchronized (this) {
            if (dispatching) {
                return; // reentrada — el loop del caller recogera los nuevos listos
            }
            dispatching = true;
        }
        try {
            while (true) {
                List<Step> ready;
                synchronized (this) {
                    ready = collectReady();
                    if (ready.isEmpty()) {
                        break;
                    }
                    for (Step s : ready) {
                        inFlight.add(s.key());
                    }
                }
                for (Step s : ready) {
                    dispatch(s);
                }
            }
        } finally {
            synchronized (this) {
                dispatching = false;
            }
        }
    }

    // ---- internals ----

    /** Debe llamarse con el monitor tomado. */
    private List<Step> collectReady() {
        List<Step> ready = new ArrayList<>();
        for (Step s : steps.values()) {
            Object k = s.key();
            if (done.contains(k) || inFlight.contains(k)) {
                continue;
            }
            boolean satisfied = true;
            for (Object d : s.deps()) {
                if (!done.contains(d)) {
                    satisfied = false;
                    break;
                }
            }
            if (satisfied) {
                ready.add(s);
            }
        }
        ready.sort((a, b) -> Integer.compare(b.priority(), a.priority()));
        return ready;
    }

    private void dispatch(Step s) {
        if (useGpu(s)) {
            dispatchGpu(s);
        } else {
            dispatchCpu(s);
        }
    }

    private boolean useGpu(Step s) {
        return s.gpu() != GpuSuitability.NEVER
                && s.gpuWork != null
                && gpuLane != null
                && gpuLane.isAvailable();
    }

    private void dispatchCpu(Step s) {
        cpuDispatched.incrementAndGet();
        executorFor(s.lane()).execute(() -> {
            try {
                if (s.asyncCpuWork != null) {
                    // Arranca el trabajo async; el future completa el step.
                    CompletableFuture<Void> f = s.asyncCpuWork.get();
                    if (f != null) {
                        f.whenComplete((value, error) -> complete(s.key()));
                        return;
                    }
                } else {
                    s.cpuWork.run();
                }
            } catch (Throwable t) {
                // Excepcion no mata al scheduler (politica Cytoplasm): se
                // registra y se completa igual para no colgar dependientes.
                System.err.println("[LaneScheduler] step CPU fallo: " + s.key() + " -> " + t);
            }
            complete(s.key());
        });
    }

    private void dispatchGpu(Step s) {
        CompletableFuture<Void> future;
        try {
            future = gpuLane.submit(s.key(), s.priority(), s.gpuWork);
        } catch (Throwable t) {
            // GPU no usable para este step -> CPU directo.
            gpuFallbacks.incrementAndGet();
            dispatchCpu(s);
            return;
        }
        if (future == null) {
            gpuFallbacks.incrementAndGet();
            dispatchCpu(s);
            return;
        }
        gpuDispatched.incrementAndGet();
        future.whenComplete((value, error) -> {
            if (error == null) {
                complete(s.key());
            } else {
                // GPU fallo asincronamente -> CPU fallback, luego completa.
                gpuFallbacks.incrementAndGet();
                dispatchCpu(s);
            }
        });
    }

    private void complete(Object key) {
        Step step;
        synchronized (this) {
            inFlight.remove(key);
            done.add(key);
            step = steps.get(key);
        }
        if (step != null && step.onComplete != null) {
            try {
                step.onComplete.run();
            } catch (Throwable t) {
                System.err.println("[LaneScheduler] onComplete fallo: " + key + " -> " + t);
            }
        }
        schedule();
    }
}
