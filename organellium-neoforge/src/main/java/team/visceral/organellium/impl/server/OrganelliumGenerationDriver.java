// [DELTA] Organellium (2026-09-21) - Module: neoforge
package team.visceral.organellium.impl.server;

import net.minecraft.server.level.ChunkGenerationTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * [DELTA] Driver de generacion paralelo - M1 de `docs/perf/plan-own-flow.md`.
 *
 * <p><b>El cuello que ataca</b>: vanilla dirige TODA la generacion desde UN hilo
 * (`ChunkMap.worldgenMailbox`). {@code runGenerationTask} hace {@code mailbox.tell(...)} por
 * task y se re-encola al completarse. Nuestro offload movio el TRABAJO de fase fuera de ese
 * hilo, pero el DIRIGIR ({@code runUntilWait}, el fan-out de {@code scheduleLayer}, el
 * re-encolado) sigue ahi -> es el punto de serializacion que nos deja en
 * <b>parallelism 2.11 contra un techo de Amdahl de 2.84</b> (74%).</p>
 *
 * <p><b>Que hace</b>: en vez de mandar cada task al mailbox single-thread de vanilla, la
 * despacha a nuestro pool. Solo cambia QUIEN llama {@code runUntilWait} - no intercepta fases
 * (a diferencia del camino 2.9 retirado, que invertia el control y deadlockeaba).</p>
 *
 * <p><b>NO bloquea</b>: {@code run()} llama {@code runUntilWait}, y si devuelve un future se
 * re-despacha al completarse. Nunca se retiene un hilo esperando. Es la leccion del fallo del
 * {@code FeaturesOrderGate}: bloquear hilos del pool lo mata de hambre.</p>
 *
 * <p><b>OJO - no marcar {@code onPoolWorker}</b>: ese guard del offloader existe para que el
 * trabajo de fase re-invocado no se re-intercepte. Si lo marcaramos aca,
 * {@code ChunkStepOffloadMixin} veria {@code onPoolWorker=true} y ejecutaria las fases INLINE
 * en este hilo, perdiendo justamente el offload.</p>
 *
 * <p><b>NO USAR: crashea (medido 2026-09-21).</b> Vanilla lo caza con su propio
 * {@code ThreadingDetector}: {@code ReportedException: Accessing PalettedContainer from
 * multiple threads}. Y la causa raiz es estructural: {@code ChunkGenerationTask.scheduleLayer}
 * no toca solo su chunk - ejecuta {@code applyStep} sobre TODO su vecindario de dependencias,
 * que llega a <b>radio 8</b> (`ChunkPyramid` pide `STRUCTURE_STARTS` a radio 8) = 17x17 = 289
 * chunks. Dos drivers a menos de 16 chunks comparten huella -> mismo chunk, dos hilos.</p>
 *
 * <p><b>Eso es exactamente por que vanilla serializa el driver en UN hilo</b>, y por que no
 * alcanza con un area lock chico: el scope correcto es el vecindario completo (17x17), que
 * ademas ENTRA EN CONFLICTO con el orden radial del chunk system (los 6 workers reciben chunks
 * de la misma anilla -> se serializan entre si). Hace falta elegir NOSOTROS que chunks
 * dirigir (M2), no solo paralelizar el driver. Ver `docs/perf/plan-own-flow.md`.</p>
 *
 * <p>Default OFF ({@code -Dorganellium.driver.parallel=true} para activar). Log de senal
 * positiva {@code [MixinGate]} para que el harness pueda probar que se aplico.</p>
 */
public final class OrganelliumGenerationDriver {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/GenerationDriver");

    /** Kill switch de runtime (default OFF). */
    public static final boolean ENABLED = Boolean.getBoolean("organellium.driver.parallel");

    private static final OrganelliumGenerationDriver INSTANCE = new OrganelliumGenerationDriver();

    private final AtomicBoolean signalLogged = new AtomicBoolean();
    private final AtomicBoolean overflowLogged = new AtomicBoolean();

    public final LongAdder dispatched = new LongAdder();
    public final LongAdder completed = new LongAdder();
    public final LongAdder failed = new LongAdder();
    /** Veces que el pool rechazo y hubo que correr en el hilo que llama. */
    public final LongAdder inlineFallback = new LongAdder();

    private OrganelliumGenerationDriver() {
    }

    public static OrganelliumGenerationDriver getInstance() {
        return INSTANCE;
    }

    /** Despacha una task de generacion. Llamado desde el server thread. */
    public void dispatch(ChunkGenerationTask task) {
        if (signalLogged.compareAndSet(false, true)) {
            LOGGER.info("[MixinGate] ParallelDriver APLICADO (flag organellium.driver.parallel={})",
                    ENABLED);
        }
        dispatched.increment();
        submit(task);
    }

    private void submit(ChunkGenerationTask task) {
        ExecutorService pool = WorldgenPhaseOffloader.getInstance().getPool();
        try {
            pool.execute(() -> run(task));
        } catch (RejectedExecutionException e) {
            // Pool cerrado (shutdown en curso): no perder la task, correrla aca.
            inlineFallback.increment();
            if (overflowLogged.compareAndSet(false, true)) {
                LOGGER.warn("[GenerationDriver] pool rechazo; cayendo a ejecucion inline");
            }
            run(task);
        }
    }

    private void run(ChunkGenerationTask task) {
        try {
            CompletableFuture<?> wait = task.runUntilWait();
            completed.increment();
            if (wait != null) {
                // Re-despachar cuando la espera se resuelva. NO bloquea este hilo.
                wait.thenRun(() -> submit(task));
            }
        } catch (Throwable t) {
            failed.increment();
            LOGGER.error("[GenerationDriver] fallo dirigiendo una task de generacion", t);
        }
    }

    public String telemetry() {
        return String.format(java.util.Locale.ROOT,
                "[GenerationDriver] dispatched=%d completed=%d failed=%d inline=%d",
                dispatched.sum(), completed.sum(), failed.sum(), inlineFallback.sum());
    }
}
