// [DELTA] Organellium (2026-09-11) - Module: neoforge - FASE 2.8.E / 2.9.B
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
// Thread-safety: ConcurrentHashMap de (ChunkPos, phase) → Context. Sin locks.
//
// Memory: solo chunks en flight tienen entrada (típicamente decenas). El
// executor libera el contexto tras ejecutar la fase.
//
// FASE 2.9.B (fix): la key es (chunk, PHASE), no solo chunk. Un chunk tiene 12
// fases; con una key solo-chunk la fase EMPTY leia el contexto de
// INITIALIZE_LIGHT (sobrescrito) -> ISE "not scheduler-safe". Bug reproducido
// en gametest16.log.

package team.visceral.organellium.impl.server;

import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * FASE 2.8.E — captura y expone el contexto vanilla por (chunk, phase) para que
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

    /** Key: ChunkPos.longKey + phase name. */
    private record Key(long chunkKey, String phase) {
    }

    /** Key: (ChunkPos.longKey, phase) → Context. */
    private final Map<Key, Context> contexts = new ConcurrentHashMap<>();

    private ChunkStepContextRegistry() {
    }

    public static ChunkStepContextRegistry getInstance() {
        return INSTANCE;
    }

    private static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    /** Captura el contexto de un (chunk, phase) al entrar a ChunkStep.apply(). */
    public void capture(String phase, WorldGenContext worldGenContext, ChunkStep step,
                        StaticCache2D<GenerationChunkHolder> region, ChunkAccess chunk) {
        if (phase == null || worldGenContext == null || step == null || region == null || chunk == null) {
            return;
        }
        var pos = chunk.getPos();
        contexts.put(new Key(chunkKey(pos.x, pos.z), phase),
                new Context(worldGenContext, step, region, chunk, System.nanoTime()));
    }

    /** Obtiene el contexto de (chunk, phase) (null si no capturado aún). */
    public Context get(int chunkX, int chunkZ, String phase) {
        return contexts.get(new Key(chunkKey(chunkX, chunkZ), phase));
    }

    /** Limpia el contexto de (chunk, phase) (tras ejecutar o descargar). */
    public void release(int chunkX, int chunkZ, String phase) {
        contexts.remove(new Key(chunkKey(chunkX, chunkZ), phase));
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
