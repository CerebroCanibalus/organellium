// [DELTA]
package team.visceral.organellium.worldgen.api;

/**
 * Interfaz del motor de worldgen.
 *
 * <p>Define el contrato para generar chunks. Las implementaciones pueden
 * delegar a vanilla o proporcionar un motor propio.
 *
 * <p>Ver ADR 0008 para el diseno completo.
 */
public interface WorldgenEngine {

    /**
     * Genera un chunk.
     *
     * @param chunkId el ID del chunk
     * @return true si el chunk se genero correctamente
     */
    boolean generateChunk(long chunkId);

    /**
     * Verifica si el motor esta disponible.
     *
     * @return true si el motor esta disponible
     */
    boolean isAvailable();
}
