// [DELTA] Organellium (2026-10-06) - Module: neoforge - E2 (mecanismo B)
package team.visceral.organellium.impl.server;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Descomposicion de la espera inter-fase en las DOS colas de vanilla + deps.
 *
 * <p>Cadena real (leida del extract, NO inventada):</p>
 * <pre>
 * ChunkMap.runGenerationTask(task)          --&gt; [A] tarea lista
 *   worldgenMailbox.tell(message(pos, ...)) --&gt; COLA del sorter (prioridad = distancia)
 *   ...servida en el hilo worldgen...
 * ChunkGenerationTask.runUntilWait()        --&gt; [B] mensaje servido
 *   scheduleLayer() -&gt; applyStep() -&gt; step.apply()  --&gt; INLINE (mismo hilo)
 *   futures de la capa pendientes -&gt; thenRun -&gt; runGenerationTask (de nuevo)
 * </pre>
 *
 * <p>Para el salto X: SS-fin ([T1], lo escribe PhaseGapStats) -&gt; [A] (fin de la
 * capa anterior = <b>deps de vecinos</b>) -&gt; [B] (<b>cola del mailbox</b>) -&gt;
 * apply begin ([T2], <b>inline ~0</b>). Si la atribucion falla (la tarea que
 * dispara el paso es de OTRO chunk, o el paso esta offloadeado), se cuenta en
 * {@code attribForeign}/{@code attribOther} en vez de medir basura.</p>
 *
 * <p>Solo activo durante el pregen. ThreadLocal: [A,B] solo vive en el hilo
 * worldgen DENTRO de runUntilWait; los workers offloadeados no lo ven (correcto:
 * su espera ya es de otra naturaleza).</p>
 */
public final class ChunkDispatchStats {
    private static final ChunkDispatchStats INSTANCE = new ChunkDispatchStats();

    public static ChunkDispatchStats getInstance() {
        return INSTANCE;
    }

    /** task -&gt; nanos de [A] (tarea encolada). Identity: equals de Object. */
    private final ConcurrentHashMap<Object, long[]> enqueued = new ConcurrentHashMap<>();
    /** {A, B} del runUntilWait en curso en EL HILO ACTUAL (o null). */
    private final ThreadLocal<long[]> current = new ThreadLocal<>();

    private volatile boolean enabled;

    /**
     * L1: ciclo de vida de {@code ChunkGenerationTask} (SIEMPRE cuenta, sin gate
     * enable: los pares create/release son universales). El delta = tareas VIVAS
     * reteniendo {@code generationRefCount} (footprint de ~(2*8+1)^2 = 289 holders
     * c/u). delta >> inflight = tareas varadas = refs huerfanas que bloquean
     * {@code toDrop} (skip {@code getGenerationRefCount() != 0}) y con ello la
     * descarga de chunks/luz.
     */
    private final java.util.concurrent.atomic.AtomicLong tasksCreated =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong tasksReleased =
            new java.util.concurrent.atomic.AtomicLong();
    /** Flags de fase por tarea viva (identity; se va en releaseClaim). */
    private final ConcurrentHashMap<Object, Byte> taskFlags = new ConcurrentHashMap<>();
    /** Muestras de canceladas para sondeo (max 8, COW por cross-thread). */
    private final java.util.concurrent.CopyOnWriteArrayList<Object> cancelledSample =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    private ChunkDispatchStats() {
    }

    /** Inyeccion en {@code ChunkGenerationTask.create} (adquiere 289 refs). */
    public void onTaskCreated(Object task) {
        tasksCreated.incrementAndGet();
        taskFlags.putIfAbsent(task, (byte) 0);
    }

    /** Inyeccion en {@code ChunkGenerationTask.releaseClaim} (libera las 289). */
    public void onTaskReleased(Object task) {
        tasksReleased.incrementAndGet();
        taskFlags.remove(task);
    }

    /** Fase DESPACHADA: runGenerationTask encolo el mensaje al sorter. */
    public void onTaskDispatched(Object task) {
        taskFlags.computeIfPresent(task, (k, f) -> (byte) (f | FLAG_DISPATCHED));
    }

    /** Fase CANCELADA (markForCancellation). */
    public void onTaskCancelled(Object task) {
        taskFlags.computeIfPresent(task, (k, f) -> (byte) (f | FLAG_CANCELLED));
        if (cancelledSample.size() < 8) {
            cancelledSample.add(task);
        }
    }

    /** Muestras de tareas canceladas varadas (max 8) para el sondeo de fases. */
    public java.util.List<Object> cancelledSamples() {
        return cancelledSample;
    }

    /** Entre las muestras varadas: cuantas llegaron a despacharse al sorter. */
    public int sampleDispatchedCount() {
        int n = 0;
        for (Object t : cancelledSample) {
            Byte f = taskFlags.get(t);
            if (f != null && (f & FLAG_DISPATCHED) != 0) {
                n++;
            }
        }
        return n;
    }

    /** Mensajes encolados al sorter y aun no servidos (se limpia en runUntilWait). */
    public int enqueuePendingCount() {
        return enqueued.size();
    }

    /** Fase SERVIDA (runUntilWait corrio al menos una vez). */
    public void onTaskServedPhase(Object task) {
        taskFlags.computeIfPresent(task, (k, f) -> (byte) (f | FLAG_SERVED));
    }

    /**
     * Histograma de fases de tareas vivas: [creada-sin-despachar,
     * despachada-sin-servir, servida-viva, CANCELADA-SIN-LIBERAR (varada)].
     */
    public long[] taskPhaseHistogram() {
        long c = 0, d = 0, s = 0, x = 0;
        for (byte f : taskFlags.values()) {
            if ((f & FLAG_CANCELLED) != 0) {
                x++;
            } else if ((f & FLAG_SERVED) != 0) {
                s++;
            } else if ((f & FLAG_DISPATCHED) != 0) {
                d++;
            } else {
                c++;
            }
        }
        return new long[]{c, d, s, x};
    }

    private static final byte FLAG_DISPATCHED = 1;
    private static final byte FLAG_SERVED = 2;
    private static final byte FLAG_CANCELLED = 4;

    public long tasksCreatedCount() {
        return tasksCreated.get();
    }

    /** Tareas vivas = creadas - liberadas. */
    public long tasksAliveCount() {
        return tasksCreated.get() - tasksReleased.get();
    }

    public void enable() {
        enqueued.clear();
        current.remove();
        enabled = true;
    }

    public void disable() {
        enabled = false;
        enqueued.clear();
        current.remove();
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** [A] runGenerationTask: la tarea (re)encola su mensaje. */
    public void onTaskEnqueued(Object task) {
        // Fase de ciclo de vida (L1): sin gate enable (los pares crean/sirven son universales).
        taskFlags.computeIfPresent(task, (k, f) -> (byte) (f | FLAG_DISPATCHED));
        if (!enabled) {
            return;
        }
        enqueued.put(task, new long[]{System.nanoTime()});
    }

    /** [B] runUntilWait HEAD: el mensaje fue servido en el hilo worldgen. */
    public void onTaskServed(Object task) {
        taskFlags.computeIfPresent(task, (k, f) -> (byte) (f | FLAG_SERVED));
        if (!enabled) {
            current.remove();
            return;
        }
        long[] a = enqueued.remove(task);
        if (a == null) {
            // Enqueue por otro camino (p.ej. reschedule) - sin A no hay cola medible.
            current.remove();
            return;
        }
        current.set(new long[]{a[0], System.nanoTime()});
    }

    /** RETURN de runUntilWait: la atribucion termina aqui. */
    public void onTaskExit() {
        current.remove();
    }

    /** {A, B} o null si no hay tarea atribuible en este hilo. */
    public long[] currentStamps() {
        return current.get();
    }
}
