// [DELTA] (2026-10-27) S3-h WAKE ASÍNCRONO: el organo final del scheduler diseccionado.
// Verdad leida (ChunkMap.runGenerationTask, vendor 1.21.1):
//     worldgenMailbox.tell(message(center, () -> {
//         var f = task.runUntilWait();
//         if (f != null) f.thenRun(() -> runGenerationTask(task)); }));
// `thenRun` corre INLINE en el hilo que completo el futuro: la cascada del DAG se camina
// DEPTH-FIRST en UNA pila - el completado de X re-entra Y en el mismo hilo, Y re-entra Z...
// Un solo root arrastra la cadena entera mientras el resto del pool mira el mailbox VACIO.
// Evidencia acumulada esta noche (ledger): parallelism == 1.0 en TODAS las configs; la tasa
// == el cap de 1 hilo medido (SERIAL-SUM 18.9 ms -> cap 53.0 vs medidos 53.4); la Q del
// decomposition = 85 ms (⊘ cola: no es drenaje); el escalonamiento de tickets reventro 4
// gaps pero NO la tasa (acorto la cascada, ⊘ la multiplic6). El cuello ES el paseo serial.
//
// El corte: re-emplazar el cuerpo de runGenerationTask (regla 17: poseer el subsistema) con
// SU replica exacta cuyo unico cambio es thenRunAsync(…, WAKE_POOL): cada completado ENTREGA
// la continuacion al pool en vez de arrastrarla en la pila propia => las cascadas se
// FRATERNIZAN: varios roots caminan el DAG a la vez; parallelism sube hacia el num de hilos y
// la tasa hacia el techo de trabajo. El re-encolado sigue por `runGenerationTask` (invoker):
// entrada identica al vanilla (mailbox.tell con la misma prioridad), solo el DESPERTAR cambia
// de hilo. El pool de wake es fijo (organellium.wake.threads, default 4): ⊘ competir con el
// pool vanilla (APC manda), se sintoniza a mano en el A/B.
//
// Flag `organellium.dispatch.wake.async` (default OFF = cuerpo original intacto).
// Senal: `[wake]` cada 4096. (o(≧∇≦o))
package team.visceral.organellium.worldgen;

import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public final class OrganelliumDispatchWake {

    private OrganelliumDispatchWake() {
    }

    public static final boolean ACTIVO =
            Boolean.getBoolean("organellium.dispatch.wake.async");

    private static final int N_HILOS =
            Math.max(1, Math.min(8, Integer.getInteger("organellium.wake.threads", 4)));

    public static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    public static final AtomicLong DESPERTADOS = new AtomicLong();
    public static final AtomicLong RECHAZADOS = new AtomicLong();

    /** Pool fijo con cola SINCRONIZADA: un wake se entrega a un hilo libre o se mide el pico
     *  (⊘ acumular wakes: backpressure honesta - si todos ocupados, CallerRuns los drena en
     *  el completador, degradando elegantemente al comportamiento inline). */
    public static final ThreadPoolExecutor POOL = new ThreadPoolExecutor(
            N_HILOS, N_HILOS, 30L, TimeUnit.SECONDS,
            new SynchronousQueue<>(),
            r -> {
                Thread t = new Thread(r, "organellium-wake");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.CallerRunsPolicy());

    public static void contar() {
        long n = DESPERTADOS.incrementAndGet();
        if (n % 4096 == 1) {
            LOGGER.info("[wake] despertados={} activos={} encola={}", n,
                    POOL.getActiveCount(), POOL.getQueue().size());
        }
    }
}
