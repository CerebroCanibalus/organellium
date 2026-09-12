// [DELTA] Organellium (2026-09-11) - Module: neoforge - FASE 2.9
//
// FASE 2.9 — OrganelliumChunkTaskDriver.
//
// Punto de INVERSION DE CONTROL: vanilla ejecuta las fases de chunks via su
// `ChunkGenerationTask` (secuencial, un chunk a la vez). Este driver drena el
// `ChunkScheduler` (DAG 12 fases por chunk) en el `WorldgenWorkerPool` y
// ejecuta fases REALES via `OrganelliumPhaseExecutor`.
//
// Análogo a C2ME: es el `TheChunkSystem` driver que reemplaza el
// `ChunkMap.runGenerationTasks()` vanilla.
//
// Flow:
//   1. `ChunkMap.runGenerationTasks()` (mixin) llama `driver.pump()` cuando
//      motor.enabled.
//   2. `pump()` drena `scheduler.readyTasks()` y las despacha al worker pool.
//   3. El worker ejecuta `OrganelliumPhaseExecutor.execute(task)` (doWork real).
//   4. Al completar, `driver.onTaskComplete(task)` marca la fase done y dispara
//      los dependents (vanilla sigue viendo el holder por sus futures).
//
// Multiplayer-first: la prioridad la calcula el scheduler (cercania al player
// via `ChunkScheduler.updatePriority`). Fase actual = FIFO por prioridad.
//
// FASE 2.9 MVP: el driver NO reemplaza `ChunkGenerationTask` todavia — solo
// demuestra que el scheduler puede drenar work REAL en paralelo. La
// integracion completa con `GenerationChunkHolder` (que el holder espere
// SOLO el future final) es FASE 2.9.B.

package team.visceral.organellium.impl.server;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.engine.scheduler.ChunkPosition;
import team.visceral.organellium.engine.scheduler.ChunkScheduler;
import team.visceral.organellium.engine.scheduler.ChunkTask;
import team.visceral.organellium.engine.workers.ChunkTaskAdapter;
import team.visceral.organellium.engine.workers.WorldgenWorkerPool;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * FASE 2.9 — driver que conecta el {@link ChunkScheduler} con el
 * {@link WorldgenWorkerPool} via {@link OrganelliumPhaseExecutor}.
 *
 * <p>Es el heartbeat del scheduler-driven worldgen: cada llamada a
 * {@link #pump()} drena las tasks listas y las ejecuta en paralelo. Cuando el
 * motor esta OFF, {@link #pump()} es no-op (vanilla sigue como source of truth).</p>
 */
public final class OrganelliumChunkTaskDriver {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/ChunkTaskDriver");

    private static final OrganelliumChunkTaskDriver INSTANCE = new OrganelliumChunkTaskDriver();

    /** Guard de reentrada: pump() se llama desde el server thread; no re-entrar. */
    private final AtomicBoolean pumping = new AtomicBoolean(false);

    /** Telemetria. */
    private final AtomicLong tasksDispatched = new AtomicLong();
    private final AtomicLong tasksCompleted = new AtomicLong();
    private final AtomicLong tasksFailed = new AtomicLong();

    private OrganelliumChunkTaskDriver() {
    }

    public static OrganelliumChunkTaskDriver getInstance() {
        return INSTANCE;
    }

    /**
     * Drena el scheduler y despacha las tasks listas al worker pool.
     * No-op si motor OFF o si ya hay un pump en curso (reentrada del server
     * thread cuando una task completa sincronicamente).
     *
     * @return numero de tasks despachadas en esta llamada
     */
    public int pump() {
        if (!EngineConfig.motorEnabled()) {
            return 0;
        }
        if (!pumping.compareAndSet(false, true)) {
            return 0; // reentrada
        }
        try {
            OrganelliumEngineBridge bridge = OrganelliumEngineBridge.getInstance();
            ChunkScheduler scheduler = bridge.scheduler();
            // FASE 2.9.B — asegura el pool arrancado (idempotente). Habilitamos
            // el bridge si aun no lo esta (el driver es el heartbeat del path
            // scheduler-driven).
            if (!bridge.isEnabled()) {
                bridge.enable();
            }
            if (!bridge.areWorkersStarted()) {
                bridge.startWorkers();
            }
            WorldgenWorkerPool pool = bridge.workerPool();
            if (scheduler == null || pool == null) {
                return 0;
            }
            Executor executor = pool.executor();
            List<ChunkTask> ready = scheduler.readyTasks();
            int dispatched = 0;
            for (ChunkTask task : ready) {
                // Skip phases already done (scheduler may have raced).
                if (scheduler.isPhaseDone(task.position(), task.phase())) {
                    continue;
                }
                // Skip tasks without captured context: vanilla hasn't entered
                // apply() for this chunk-phase yet. The ChunkStepMixin captures
                // it on apply() HEAD; until then we can't execute the phase
                // from a worker. Vanilla will execute it (source of truth).
                if (ChunkStepContextRegistry.getInstance()
                        .get(task.position().x(), task.position().z()) == null) {
                    continue;
                }
                try {
                    ChunkTaskAdapter adapter = new ChunkTaskAdapter(task, () -> {
                        // onComplete no-op: el executor real corre via PhaseExecutor.
                    });
                    final int px = task.position().x();
                    final int pz = task.position().z();
                    final String phase = task.phase();
                    executor.execute(() -> {
                        try {
                            OrganelliumPhaseExecutor.getInstance().execute(task);
                            scheduler.markPhaseDone(task.position(), task.phase());
                            tasksCompleted.incrementAndGet();
                            // FASE 2.9.B — completa el future que vanilla espera.
                            ChunkStepContextRegistry.Context ctx =
                                    ChunkStepContextRegistry.getInstance().get(px, pz);
                            PendingPhaseFutures.getInstance().complete(px, pz, phase,
                                    ctx != null ? ctx.chunk() : null, null);
                        } catch (Throwable t) {
                            tasksFailed.incrementAndGet();
                            LOGGER.warn("[FASE 2.9] task {} {} fallo: {}",
                                    task.position(), task.phase(), t.toString());
                            // Completa exceptional para desbloquear a vanilla
                            // (no dejar el holder colgado).
                            PendingPhaseFutures.getInstance().complete(px, pz, phase, null, t);
                        }
                    });
                    tasksDispatched.incrementAndGet();
                    dispatched++;
                } catch (RejectedExecutionException e) {
                    // Pool shutting down — stop this pump round.
                    break;
                }
            }
            return dispatched;
        } finally {
            pumping.set(false);
        }
    }

    /** true si el motor esta ON (el driver tiene control). */
    public boolean isActive() {
        return EngineConfig.motorEnabled();
    }

    public long tasksDispatched() {
        return tasksDispatched.get();
    }

    public long tasksCompleted() {
        return tasksCompleted.get();
    }

    public long tasksFailed() {
        return tasksFailed.get();
    }

    public String report() {
        return "driver_active=" + isActive()
                + " | dispatched=" + tasksDispatched()
                + " | completed=" + tasksCompleted()
                + " | failed=" + tasksFailed();
    }

    /** Reset para tests / world reload. */
    public void reset() {
        tasksDispatched.set(0);
        tasksCompleted.set(0);
        tasksFailed.set(0);
    }
}
