// [DELTA] Organellium (2026-10-06) - Module: neoforge - ADR 0012 F1 (own-flow v2)
package team.visceral.organellium.impl.server.scheduler;

import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * F1 - scheduler por CAPAS: dueno del ORDER de reanudacion de las tareas de
 * generacion, reutilizando la barrera de capa de vanilla tal cual.
 *
 * <p><b>Por que (ADR 0012)</b>: vanilla reanuda cada {@link ChunkGenerationTask}
 * via {@code worldgenMailbox.tell(...)} con prioridad = distancia al jugador =
 * OLA RADIAL. E2 midio que eso es el resorte: D = 99% de la espera (la banda-ahead
 * de SS r~8-11 se sirve ULTIMO y todos la esperan; D ~= banda/tasa, ecuacion
 * verificada en 6 corridas). El prewarm (E3) no pudo atacarlo porque los tickets
 * no reordenan la cola. Solo el DUENO del orden puede servir por criticidad.</p>
 *
 * <p><b>F1 = equivalencia</b>: mismo maquinaria de vanilla (task, scheduleLayer,
 * futuros, claims, releaseClaim - TODO dentro de runUntilWait), solo cambia el
 * medio de despacho: UN hilo propio ({@code organellium-sched}) con cola
 * prioritaria en vez del mailbox por distancia. Orden de F1 = distancia Chebyshev
 * al origen (equivalente al queueLevel del player en el centro del pregen),
 * desempate por (x,z) = DETERMINISTA. F2 cambiara la prioridad a criticidad.</p>
 *
 * <p><b>Lo que NO toca</b>: tickets/DistanceManager (admision = vanilla + pregen
 * driver), {@code holder.applyStep} (pasos inline donde corre el drain), unload.
 * El universo de tareas entra por {@link #submitAll} desde
 * {@code MixinChunkMapOwnScheduling} (overworld-only, fix P6).</p>
 *
 * <p>Kill switch: flag {@code organellium.scheduler} (default OFF = vanilla
 * exacto). Pedagogia P6: sin gates de anillo - <b>jamas programar lo que no esta
 * listo NUESTROSELLOS</b>; la barrera de capa de vanilla ya hace el "no despachar
 * hasta que la capa anterior completa" y no puede dejar chunks plantados.</p>
 *
 * <p><b>F1.4 (2026-10-07): -28.3% con drain take-un-por-uno</b> (3/3 pares, cero
 * solape; MSPT +42%, parallelism 1.19 -&gt; 0.69, workerTime -81% = pool de fases
 * muerto de hambre). El extract vanilla (`ProcessorMailbox.run()`) prueba que la
 * estructura mono-hilo NO es el delta (vanilla despacha 1 task por dispatch al
 * executor = mas overhead por ciclo que nuestro take y aun asi gana): el delta es
 * CUANTO TRABAJA DISPONE el drain por ciclo y a que costo de locks. Por eso dos
 * cambios medicibles:</p>
 *
 * <p><b>A - OLA (batch)</b>: tras el {@code take()} que despierta al drain, se
 * vacia la PBQ con {@code drainTo} hasta {@link #BATCH} tareas Y SE EJECUTAN en
 * orden de prioridad: 1 adquisicion de lock de la PBQ por ola en vez de 1 por
 * tarea (el lock lo compiten los resubmit de los workers del pool). El orden
 * (distancia/criticidad) se preserva: drainTo hace pop de la cabeza del heap.</p>
 *
 * <p><b>E - PRESUPUESTO DE ADMISION</b>: {@code accept()} corre en el server
 * thread; su coste se mide (avg/max por llamada) contra el presupuesto
 * {@link #ADMIT_BUDGET_NS} y se expone en telemetria. Si max &gt; budget, el
 * resultado {@code EXCEDIDO} autoriza la diferida de cola (fuera del tick) en la
 * siguiente iteracion - el cap por construccion vive en {@link #ADMIT_MAX_PER_CALL}.
 * La sonda {@code ocupado/ventana} del drain (tiempo en runUntilWait vs ventana
 * de 10s) es la que decide si el cuello es DRENAJE (ola ayuda) o INSUMO
 * (orden/dependencias).</p>
 */
public final class LayerScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/LayerSched");

    /** Flag ya reenviado en build.gradle.kts (verificado en scheduler-design.md). */
    public static final boolean ENABLED = Boolean.getBoolean("organellium.scheduler");

    /**
     * F2 - ORDEN POR CRITICIDAD (la palanca E2). Con OFF (=F1) la cola ordena por
     * distancia (equivalencia al sorter de vanilla). Con ON ordena por
     * {@code scheduledStatus} ASC: primero las tareas cuya PROXIMA capa es temprana
     * (los SS de la banda-ahead r~11 que todos esperan - D = 99% de la espera),
     * despues los receivers. Los indices solo suben (cada task avanza su capa en
     * el drain) -> no hay suministro infinito de indices bajos -> sin starvation.
     *
     * <p>Estabilidad de la clave: {@code scheduledStatus} solo lo escribe el hilo
     * de drain dentro de runUntilWait (cuando la task NO esta en la cola); mientras
     * esta encolada el valor es estable. Lecturas cross-thread del comparator =
     * orden heuristic rancio como mucho (referencias atomicas), jamas corrupcion.</p>
     */
    public static final boolean CRITICAL_ORDER =
            Boolean.getBoolean("organellium.scheduler.critical");

    /** A - tamano maximo de ola: drainTo tras el take() de despertar.
     *  1 lock de PBQ por ola en vez de 1 por tarea. */
    private static final int BATCH = 64;

    /** E - presupuesto de admision por llamada en el server thread (2ms).
     *  Si `accept()` (solo enqueue) lo excede, la telemetria marca EXCEDIDO y el
     *  cap {@link #ADMIT_MAX_PER_CALL} acota el trabajo encolable por llamada. */
    private static final long ADMIT_BUDGET_NS = 2_000_000L;

    /** E - tope de tareas encoladas por accept() (limite constructivo del tick):
     *  el excedente queda en `deferredAdmission` (solo server thread) y se admite
     *  en la siguiente llamada. 4096 x ~100ns ~ 0.4ms < budget. */
    private static final int ADMIT_MAX_PER_CALL = 4096;

    /** Orden determinista F1: distancia Chebyshev al origen, desempate (x,z).
     *  DEBE declararse ANTES de INSTANCE: los initializers de instancia corren
     *  durante `new LayerScheduler()` y un ORDER null = PBQ con orden natural
     *  -> ClassCastException (bug F1 2026-10-07). */
    private static final Comparator<ChunkGenerationTask> ORDER = (a, b) -> {
        if (CRITICAL_ORDER) {
            int la = layerIndex(a);
            int lb = layerIndex(b);
            if (la != lb) {
                return Integer.compare(la, lb);
            }
        }
        int da = cheb(a);
        int db = cheb(b);
        if (da != db) {
            return Integer.compare(da, db);
        }
        int cx = Integer.compare(a.getCenter().getPos().x, b.getCenter().getPos().x);
        return cx != 0 ? cx : Integer.compare(a.getCenter().getPos().z, b.getCenter().getPos().z);
    };

    /** Capa actual de la task (null = nunca arranco -> EMPTY = -1 = primero). */
    private static int layerIndex(ChunkGenerationTask t) {
        net.minecraft.world.level.chunk.status.ChunkStatus s = t.scheduledStatus;
        return s == null ? -1 : s.getIndex();
    }

    private static int cheb(ChunkGenerationTask t) {
        ChunkPos p = t.getCenter().getPos();
        return Math.max(Math.abs(p.x), Math.abs(p.z));
    }

    private static final LayerScheduler INSTANCE = new LayerScheduler();

    public static LayerScheduler getInstance() {
        return INSTANCE;
    }

    private final PriorityBlockingQueue<ChunkGenerationTask> queue =
            new PriorityBlockingQueue<>(256, ORDER);
    private final AtomicBoolean threadStarted = new AtomicBoolean();
    private final AtomicInteger epoch = new AtomicInteger();
    /** Identidad del ChunkMap dueño: cambio de mundo -> purga (epoca nueva). */
    private volatile Object lastMap;

    // Telemetria (regla 14: visible, no a ciegas).
    public final LongAdder submitted = new LongAdder();
    public final LongAdder resumes = new LongAdder();
    public final LongAdder completed = new LongAdder();
    public final LongAdder failures = new LongAdder();
    /** A - olas despachadas y tareas extraidas fuera del take() inicial. */
    private final LongAdder waves = new LongAdder();
    private final LongAdder waveTasks = new LongAdder();
    /** Sonda: nanos DENTRO de runUntilWait (drain ocupado vs ventana). */
    private final LongAdder busyNanos = new LongAdder();
    /** E - coste de accept() en el server thread (llamadas/tareas/nanos/max). */
    private final LongAdder admitCalls = new LongAdder();
    private final LongAdder admitTasks = new LongAdder();
    private final LongAdder admitNanos = new LongAdder();
    private final AtomicInteger admitMaxWindowNs = new AtomicInteger();
    /** Snapshots para deltas de ventana en maybeTelemetry. */
    private long prevBusyNanos;
    private long prevAdmitCalls;
    private long prevAdmitNanos;
    private volatile long lastFailLogNanos;
    private volatile long lastTelemetryNanos;
    /** E - excedente de admision diferido al proximo tick (solo server thread:
     *  accept() unico escritor, llamado desde runGenerationTasks = server thread). */
    private final java.util.ArrayList<ChunkGenerationTask> deferredAdmission =
            new java.util.ArrayList<>();

    private LayerScheduler() {
    }

    /**
     * Entrada desde runGenerationTasks (server thread). Si el ChunkMap dueño
     * cambio (mundo nuevo/cierre), purga la cola y avanza la epoca: el drain
     * descarta tareas de epocas viejas al tomarlas.
     *
     * <p><b>E - presupuesto</b>: el coste de la llamada se mide; el enqueue se
     * CORTA al presupuesto {@link #ADMIT_BUDGET_NS} (chequeo cada 16 adds ->
     * overshoot acotado a ~16 tareas) y el excedente se difiere al siguiente
     * tick (misma garantia de progreso: lo diferido se admite PRIMERO en la
     * proxima llamada, FIFO; ademas existe el cap de {@link #ADMIT_MAX_PER_CALL}
     * como limite constructivo). Smoke 2026-10-07: un pico real de 15.4ms en una
     * sola llamada (PBQ en contencion con el drain durante el flood) = la
     * evidencia de que el corte por tiempo importa.</p>
     */
    public void accept(Object ownerMap, java.util.List<ChunkGenerationTask> pending) {
        if (!ENABLED) {
            return;
        }
        if (ownerMap != lastMap) {
            if (lastMap != null) {
                newEpoch();
                LOGGER.info("[LayerSched] mundo cambio -> epoca {}, cola purgada", epoch.get());
            }
            lastMap = ownerMap;
        }
        if (pending.isEmpty() && deferredAdmission.isEmpty()) {
            return;
        }
        long t0 = System.nanoTime();
        long budgetEnd = t0 + ADMIT_BUDGET_NS;
        int admitted = 0;
        // 1) Lo diferido del tick anterior (FIFO: no retrasar lo ya prometido),
        //    cortado por presupuesto - lo no admitido queda primero en la lista.
        int di = 0;
        for (; di < deferredAdmission.size(); di++) {
            if ((di & 15) == 0 && System.nanoTime() > budgetEnd) {
                break;
            }
            queue.add(deferredAdmission.get(di));
            submitted.increment();
            admitted++;
        }
        if (di > 0) {
            deferredAdmission.subList(0, di).clear();
        }
        // 2) pending nuevo, mismo corte (tiempo + tope constructivo).
        int pi = 0;
        for (; pi < pending.size(); pi++) {
            if (admitted >= ADMIT_MAX_PER_CALL) {
                break;
            }
            if ((pi & 15) == 0 && System.nanoTime() > budgetEnd) {
                break;
            }
            queue.add(pending.get(pi));
            submitted.increment();
            admitted++;
        }
        if (pi < pending.size()) {
            // La cola diferida conserva el orden de llegada: lo viejo (arriba)
            // se admite antes que lo nuevo de este tick.
            deferredAdmission.addAll(pending.subList(pi, pending.size()));
        }
        long dt = System.nanoTime() - t0;
        admitCalls.increment();
        admitTasks.add(pending.size());
        admitNanos.add(dt);
        int prevMax;
        int dtInt = dt > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) dt;
        while (dtInt > (prevMax = admitMaxWindowNs.get())
                && !admitMaxWindowNs.compareAndSet(prevMax, dtInt)) {
            // reintento CAS
        }
        if (!pending.isEmpty() || admitted > 0) {
            ensureThread();
        }
    }

    /** Reanudacion encadenada (desde el future de la capa, cualquier hilo). */
    private void resubmit(ChunkGenerationTask task) {
        resumes.increment();
        queue.add(task);
    }

    private void ensureThread() {
        if (!threadStarted.compareAndSet(false, true)) {
            return;
        }
        Thread t = new Thread(this::drainLoop, "organellium-sched");
        t.setDaemon(true);
        t.setUncaughtExceptionHandler((th, ex) -> {
            LOGGER.error("[LayerSched] hilo muerto: {}", ex.toString());
            threadStarted.set(false);
        });
        t.start();
        LOGGER.info("[LayerSched] hilo organellium-sched arrancado (orden={})",
                CRITICAL_ORDER ? "criticidad (capa ASC)" : "distancia Chebyshev");
    }

    /**
     * Drain unico (equivalente al mailbox worldgen: UN hilo ejecuta la
     * bookkeeping de capas; las fases se desvian al pool via motor.enabled).
     *
     * <p><b>A - ola</b>: el take() solo despierta; despues {@code drainTo}
     * extrae hasta {@link #BATCH} tareas en orden de prioridad y se corren de
     * una sentada (1 lock de PBQ por ola). La sonda busy/ventana de
     * maybeTelemetry dice si este drain es el cuello (ocupado ~ ventana) o si
     * esta sin insumo (ocupado &lt;&lt; ventana = dependencias/orden).</p>
     */
    private void drainLoop() {
        int myEpoch = epoch.get();
        while (true) {
            ChunkGenerationTask first;
            try {
                first = queue.take();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
            java.util.ArrayList<ChunkGenerationTask> wave = new java.util.ArrayList<>(BATCH);
            queue.drainTo(wave, BATCH);
            waves.increment();
            waveTasks.add(wave.size());
            runOne(first, myEpoch);
            for (int i = 0; i < wave.size(); i++) {
                if (epoch.get() != myEpoch) {
                    // Mundo nuevo (o shutdown): descartar tareas de la epoca vieja.
                    break;
                }
                runOne(wave.get(i), myEpoch);
            }
            maybeTelemetry();
        }
    }

    /** Ciclo de una tarea + sonda de ocupacion del drain. */
    private void runOne(ChunkGenerationTask task, int myEpoch) {
        if (epoch.get() != myEpoch) {
            return;
        }
        long t0 = System.nanoTime();
        try {
            java.util.concurrent.CompletableFuture<?> f = task.runUntilWait();
            if (f == null) {
                completed.increment();
            } else {
                // Mismo encadenado que vanilla (thenRun -> runGenerationTask),
                // solo que NUESTRA cola reanuda en vez del sorter.
                f.thenRun(() -> resubmit(task));
            }
        } catch (Throwable ex) {
            failures.increment();
            long now = System.nanoTime();
            if (now - lastFailLogNanos > 5_000_000_000L) {
                lastFailLogNanos = now;
                LOGGER.error("[LayerSched] runUntilWait fallo ({} veces): {}",
                        failures.sum(), ex.toString());
            }
        } finally {
            busyNanos.add(System.nanoTime() - t0);
        }
    }

    /** Invalida las tareas encoladas de una epoca anterior (mundo nuevo). */
    private void newEpoch() {
        epoch.incrementAndGet();
        queue.clear();
        deferredAdmission.clear();
        // El hilo drain sigue vivo (chequea epoca en cada take); NO se resetea
        // threadStarted aqui - solo el handler de muerte lo limpia.
    }

    private void maybeTelemetry() {
        long now = System.nanoTime();
        long window = now - lastTelemetryNanos;
        if (window < 10_000_000_000L) {
            return;
        }
        lastTelemetryNanos = now;
        // A - olas: tareas por ola promedio de la ventana.
        long w = waves.sum();
        long wt = waveTasks.sum();
        // Sonda - drain ocupado (runUntilWait) vs ventana de 10s.
        long busy = busyNanos.sum();
        long busyDelta = busy - prevBusyNanos;
        prevBusyNanos = busy;
        // E - coste de accept() en el tick: avg de la ventana + max de la ventana.
        long calls = admitCalls.sum();
        long callsDelta = calls - prevAdmitCalls;
        prevAdmitCalls = calls;
        long nanos = admitNanos.sum();
        long nanosDelta = nanos - prevAdmitNanos;
        prevAdmitNanos = nanos;
        long maxNs = admitMaxWindowNs.getAndSet(0);
        long avgUs = callsDelta > 0 ? (nanosDelta / callsDelta) / 1_000L : 0L;
        String budget = maxNs > ADMIT_BUDGET_NS ? "EXCEDIDO" : "ok";
        LOGGER.info("[LayerSched] {} tandas={} tareasOla={} ocupado={}/{}s "
                        + "admision=avg {}us max {}us {} diferidas={}",
                telemetry(), w, wt,
                String.format(java.util.Locale.ROOT, "%.1f", busyDelta / 1e9),
                String.format(java.util.Locale.ROOT, "%.0f", window / 1e9),
                avgUs, maxNs / 1_000L, budget, deferredAdmission.size());
    }

    public String telemetry() {
        return String.format(java.util.Locale.ROOT,
                "[LayerSched] encolados=%d submitidos=%d reanudados=%d completados=%d fallos=%d",
                queue.size(), submitted.sum(), resumes.sum(), completed.sum(), failures.sum());
    }
}
