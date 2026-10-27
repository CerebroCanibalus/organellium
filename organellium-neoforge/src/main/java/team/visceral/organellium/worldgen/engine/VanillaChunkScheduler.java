// [DELTA]
// [PENDIENTE] ADR 0008: adaptador MC<->engine SIN INSTANCIAR - ver AGENTS.md > COMPONENTES SIN CABLEAR
package team.visceral.organellium.worldgen.engine;

import team.visceral.organellium.worldgen.api.ChunkScheduler;

/**
 * Implementacion de ChunkScheduler que delega a vanilla.
 *
 * <p>Esta es la implementacion por defecto. No hace nada especial — solo
 * delega a vanilla. Las implementaciones optimizadas pueden reemplazar
 * esta clase.
 *
 * <p>Ver ADR 0008 para el diseno completo.
 */
public class VanillaChunkScheduler implements ChunkScheduler {

    @Override
    public boolean scheduleChunk(long chunkId, int priority) {
        // Delegar a vanilla: no hacer nada, vanilla ya programa el chunk
        return true;
    }

    @Override
    public boolean isAvailable() {
        return true;
    }
}
