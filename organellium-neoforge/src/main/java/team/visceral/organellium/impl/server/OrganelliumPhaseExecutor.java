// [DELTA] Organellium (2026-09-11) - Module: neoforge - FASE 2.8.E
package team.visceral.organellium.impl.server;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.engine.workers.WorldgenWorkerPool;
import team.visceral.organellium.engine.scheduler.ChunkTask;

/**
 * FASE 2.8.E — ejecuta una fase vanilla REAL desde un worker del
 * {@link WorldgenWorkerPool}.
 *
 * <p>Es el puente entre el {@code ChunkScheduler} (engine, puro) y el
 * {@code ChunkStatusTask.doWork} (vanilla). Análogo a C2ME's
 * {@code VanillaWorldGenerationDelegate}: toma una {@link ChunkTask} del
 * scheduler, recupera el contexto capturado por
 * {@link ChunkStepContextRegistry}, y ejecuta la fase en el thread actual.</p>
 *
 * <p><b>Deadlock avoidance</b> (F8 lesson): el {@code doWork} de BIOMES/NOISE/
 * SURFACE/CARVERS NO usa el main dispatcher de vanilla (solo dispatch
 * síncrono + ejecución local). Ejecutarlo desde un pool separado
 * ({@code WorldgenPhaseOffloader.getPool()}) es seguro. FEATURES/LIGHT/SPAWN
 * sí usan el main dispatcher — están EXCLUIDOS del scheduler-driven path
 * para evitar el deadlock documentado de F8.</p>
 *
 * <p>Fases soportadas (mismo set que {@code ChunkStepOffloadMixin}):
 * BIOMES, NOISE, SURFACE, CARVERS.</p>
 */
public final class OrganelliumPhaseExecutor implements WorldgenWorkerPool.PhaseExecutor {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/PhaseExecutor");

    private static final OrganelliumPhaseExecutor INSTANCE = new OrganelliumPhaseExecutor();

    /** Fases seguras para ejecutar desde un pool separado (sin main dispatcher). */
    private static final java.util.Set<String> SAFE_PHASES = java.util.Set.of(
            "BIOMES", "NOISE", "SURFACE", "CARVERS"
    );

    private OrganelliumPhaseExecutor() {
    }

    public static OrganelliumPhaseExecutor getInstance() {
        return INSTANCE;
    }

    @Override
    public void execute(ChunkTask task) throws Exception {
        ChunkStepContextRegistry.Context ctx = ChunkStepContextRegistry.getInstance()
                .get(task.position().x(), task.position().z());
        if (ctx == null) {
            // No context captured yet (vanilla hasn't entered apply() for this
            // chunk). The scheduler should not have drained this task — skip.
            throw new IllegalStateException(
                    "FASE 2.8.E: no ChunkStep context for " + task.position() + " phase " + task.phase());
        }
        String phase = ctx.phaseName();
        if (!SAFE_PHASES.contains(phase)) {
            // Not a scheduler-driven phase — the task should not be in the
            // scheduler. Defensive skip.
            throw new IllegalStateException(
                    "FASE 2.8.E: phase " + phase + " is not scheduler-safe");
        }
        // Execute the vanilla phase on THIS worker thread. We call step.apply()
        // (not step.task().doWork()) so the vanilla thenApply(completeChunkGeneration)
        // runs too — otherwise the chunk never gets marked COMPLETE. The
        // recursive mixin interception is prevented by the pool-worker guard.
        try {
            WorldgenPhaseOffloader offloader = WorldgenPhaseOffloader.getInstance();
            offloader.setOnPoolWorker(true);
            ctx.step().apply(ctx.worldGenContext(), ctx.region(), ctx.chunk()).join();
        } catch (Throwable t) {
            LOGGER.error("[FASE 2.9] phase {} for {} failed: {}", phase, task.position(), t.toString());
            throw new RuntimeException(t);
        } finally {
            WorldgenPhaseOffloader.getInstance().setOnPoolWorker(false);
        }
    }
}
