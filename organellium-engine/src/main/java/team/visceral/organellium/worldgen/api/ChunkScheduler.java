// [DELTA]
package team.visceral.organellium.worldgen.api;

/**
 * Interfaz del scheduler de chunks.
 *
 * <p>Define el contrato para programar la generacion de chunks. Las
 * implementaciones pueden delegar a vanilla o proporcionar un scheduler propio.
 *
 * <p>Ver ADR 0008 para el diseno completo.
 */
public interface ChunkScheduler {

    /**
     * Programa un chunk para generacion.
     *
     * @param chunkId el ID del chunk
     * @param priority la prioridad del chunk
     * @return true si el chunk se programo correctamente
     */
    boolean scheduleChunk(long chunkId, int priority);

    /**
     * Verifica si el scheduler esta disponible.
     *
     * @return true si el scheduler esta disponible
     */
    boolean isAvailable();
}
