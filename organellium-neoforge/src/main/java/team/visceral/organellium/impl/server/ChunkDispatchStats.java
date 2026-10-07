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

    private ChunkDispatchStats() {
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
        if (!enabled) {
            return;
        }
        enqueued.put(task, new long[]{System.nanoTime()});
    }

    /** [B] runUntilWait HEAD: el mensaje fue servido en el hilo worldgen. */
    public void onTaskServed(Object task) {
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
