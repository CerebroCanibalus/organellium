// [DELTA] Organellium (2026-10-07) - Module: neoforge - L1 (muro de luz)
package team.visceral.organellium.impl.server;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * L1: guards que hacen SEGURA la liberacion sincrona de tareas canceladas
 * ({@code organellium.pregen.syncRelease}).
 *
 * <p>Problema vanilla: las re-drive de tareas canceladas se encolan al sorter con
 * queueLevel 42+ y se starvean todo el pregen (bucket ascendente) -> la tarea
 * nunca ejecuta {@code releaseClaim} -> {@code generationRefCount} varado ->
 * {@code processUnloads} salta todo -> chunks/luz O(area) -> OOM.</p>
 *
 * <p>Al sincronizar la liberacion en el momento del cancelamiento, puede haber
 * carreras entre el run sincrono y (a) el mensaje stale ya en el sorter y (b) la
 * cadena future->thenRun. Estos guards las hacen inocuas:</p>
 * <ul>
 *   <li>{@link #beginRun}/{@link #endRun}: single-flight por tarea via
 *       AtomicReference&lt;Thread&gt; - la segunda invocacion retorna null sin tocar
 *       estado (el CAS del owner evita que el RETURN del skipeado limpie al dueño).</li>
 *   <li>{@link #claimRelease}: releaseClaim idempotente - la segunda llamada es
 *       no-op (sin "More releases than claims").</li>
 * </ul>
 *
 * <p>Sets debiles: la entrada muere con la tarea (GC) cuando nada la referencia.</p>
 */
public final class GenerationTaskGuard {

    private GenerationTaskGuard() {
    }

    /** Owner del run en curso POR TAREA (null/ausente = libre). */
    private static final java.util.concurrent.ConcurrentHashMap<Object, Thread> RUN_OWNER =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Identidad de la tarea que ya ejecuto releaseClaim. */
    private static final Set<Object> RELEASED =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    /**
     * Intenta tomar el run de la tarea. {@code false} = otra invocacion de LA MISMA
     * tarea esta en curso (el llamador DEBE abortar sin tocar estado). Tareas
     * distintas no se pisan (owner por clave).
     */
    public static boolean beginRun(Object task) {
        return RUN_OWNER.putIfAbsent(task, Thread.currentThread()) == null;
    }

    /**
     * Libera el run si (y solo si) el llamador es el dueño de ESA tarea. El RETURN
     * del skipeado hace remove(task, hilo-ajeno) = falla = no-op correcto.
     */
    public static void endRun(Object task) {
        RUN_OWNER.remove(task, Thread.currentThread());
    }

    /** {@code true} = esta llamada debe ejecutar releaseClaim; {@code false} = ya liberó. */
    public static boolean claimRelease(Object task) {
        return RELEASED.add(task);
    }
}
