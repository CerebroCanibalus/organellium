// [DELTA] Organellium (2026-09-11) - Module: neoforge - FASE 2.8.E
//
// FASE 2.8.E — ChunkStepContextRegistry.
//
// El ChunkScheduler (engine) modela el DAG de fases (12 por chunk) y el
// WorldgenWorkerPool los drena en paralelo. Pero para ejecutar una fase REAL
// el scheduler necesita el contexto vanilla: WorldGenContext (generator,
// random state, light engine) + StaticCache2D<GenerationChunkHolder> (region)
// + el ChunkStep concreto + el ChunkAccess.
//
// Ese contexto SOLO existe dentro de ChunkStep.apply(), que vanilla crea por
// chunk-phase. Este registry lo captura cuando el ChunkStepMixin intercepta
// apply() y lo expone al WorldgenWorkerPool cuando el scheduler drena la
// task correspondiente.
//
// Patrón análogo a C2ME: TheChunkSystem recibe el ChunkLoadingContext con
// (tacs, schedulingManager, dependencies) en makeContext() y lo usa para
// ejecutar cada fase.
//
// Thread-safety: ConcurrentHashMap de ChunkPos → Context. Sin locks.
//
// Memory: solo chunks en flight tienen entrada (típicamente decenas).

package team.visceral.organellium.impl.server;

import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * FASE 2.8.E — captura y expone el contexto vanilla por chunk-phase para que
 * el WorldgenWorkerPool pueda ejecutar fases REALES desde el scheduler.
 */
public final class ChunkStepContextRegistry {

    private static final ChunkStepContextRegistry INSTANCE = new ChunkStepContextRegistry();

    /**
     * Un frame de ejecución capturado en ChunkStep.apply().
     *
     * <p>{@code step} + {@code chunk} + {@code region} + {@code worldGenContext}
     * son exactamente los argumentos que vanilla pasa a
     * {@code ChunkStatusTask.doWork(context, step, region, chunk)}. Con estos
     * 4 podemos re-ejecutar la fase desde cualquier thread.</p>
     */
    public record Context(
            WorldGenContext worldGenContext,
            ChunkStep step,
            StaticCache2D<GenerationChunkHolder> region,
            ChunkAccess chunk,
            long capturedAtNanos) {

        /** Returns the phase name (uppercase, no namespace) of the captured step. */
        public String phaseName() {
            String raw = step.targetStatus().getName();
            int colon = raw.indexOf(':');
            return (colon >= 0 ? raw.substring(colon + 1) : raw).toUpperCase(java.util.Locale.ROOT);
        }
    }

    /** Key: ChunkPos.asLong(x,z) → Context. */
    private final Map<Long, Context> contexts = new ConcurrentHashMap<>();

    private ChunkStepContextRegistry() {
    }

    public static ChunkStepContextRegistry getInstance() {
        return INSTANCE;
    }

    private static long key(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    /** Captura el contexto de un chunk al entrar a ChunkStep.apply(). */
    public void capture(WorldGenContext worldGenContext, ChunkStep step,
                        StaticCache2D<GenerationChunkHolder> region, ChunkAccess chunk) {
        if (worldGenContext == null || step == null || region == null || chunk == null) {
            return;
        }
        var pos = chunk.getPos();
        contexts.put(key(pos.x, pos.z),
                new Context(worldGenContext, step, region, chunk, System.nanoTime()));
    }

    /** Obtiene el contexto de un chunk (null si no capturado aún). */
    public Context get(int chunkX, int chunkZ) {
        return contexts.get(key(chunkX, chunkZ));
    }

    /** Limpia el contexto de un chunk (FULL o descarga). */
    public void release(int chunkX, int chunkZ) {
        contexts.remove(key(chunkX, chunkZ));
    }

    /** Número de contextos en flight (telemetría). */
    public int size() {
        return contexts.size();
    }

    /** Limpia todo (world unload / bridge disable). */
    public void clear() {
        contexts.clear();
    }

    /** Reporte para /organellium engine status. */
    public String report() {
        return "contexts_in_flight=" + contexts.size();
    }
}
