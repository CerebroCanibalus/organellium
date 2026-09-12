// [DELTA] Organellium (2026-09-11) - Module: neoforge - FASE 2.8.E / 2.9.B
package team.visceral.organellium.impl.server;

import net.minecraft.world.level.chunk.ChunkAccess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.engine.workers.WorldgenWorkerPool;
import team.visceral.organellium.engine.scheduler.ChunkTask;

import java.util.Locale;

/**
 * FASE 2.8.E / 2.9.B — ejecuta una fase vanilla REAL desde un worker.
 *
 * <p>Es el puente entre el scheduler (engine, puro) y el
 * {@code ChunkStatusTask.doWork} (vanilla). Toma un (chunk, phase) del
 * driver, recupera el contexto capturado por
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

    /** True si la fase (case-insensitive) puede correr en el pool scheduler-driven. */
    public static boolean isSafePhase(String phase) {
        return phase != null && SAFE_PHASES.contains(phase.toUpperCase(Locale.ROOT));
    }

    @Override
    public void execute(ChunkTask task) throws Exception {
        execute(task.position().x(), task.position().z(), task.phase());
    }

    /**
     * Ejecuta la fase (chunkX, chunkZ, phase) en el thread actual usando el
     * contexto capturado. Retorna el ChunkAccess (para completar el future
     * que vanilla espera). Lanza si falta el contexto o la fase no es safe.
     */
    public ChunkAccess execute(int chunkX, int chunkZ, String phase) throws Exception {
        ChunkStepContextRegistry.Context ctx = ChunkStepContextRegistry.getInstance()
                .get(chunkX, chunkZ, phase);
        if (ctx == null) {
            // No context captured yet (vanilla hasn't entered apply() for this
            // chunk-phase). The driver should not have claimed this phase — skip.
            throw new IllegalStateException(
                    "FASE 2.9.B: no ChunkStep context for (" + chunkX + "," + chunkZ + ") phase " + phase);
        }
        if (!isSafePhase(phase)) {
            throw new IllegalStateException(
                    "FASE 2.9.B: phase " + phase + " is not scheduler-safe");
        }
        // Execute the vanilla phase on THIS worker thread. We call step.apply()
        // (not step.task().doWork()) so the vanilla thenApply(completeChunkGeneration)
        // runs too — otherwise the chunk never gets marked COMPLETE. The
        // recursive mixin interception is prevented by the pool-worker guard.
        try {
            WorldgenPhaseOffloader offloader = WorldgenPhaseOffloader.getInstance();
            offloader.setOnPoolWorker(true);
            ctx.step().apply(ctx.worldGenContext(), ctx.region(), ctx.chunk()).join();
            return ctx.chunk();
        } catch (Throwable t) {
            LOGGER.error("[FASE 2.9] phase {} for ({},{}) failed", phase, chunkX, chunkZ, t);
            throw new RuntimeException(t);
        } finally {
            WorldgenPhaseOffloader.getInstance().setOnPoolWorker(false);
            // El contexto ya no se necesita: libera memoria.
            ChunkStepContextRegistry.getInstance().release(chunkX, chunkZ, phase);
        }
    }
}
