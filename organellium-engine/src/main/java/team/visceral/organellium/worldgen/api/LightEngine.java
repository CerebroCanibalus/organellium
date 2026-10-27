// [DELTA]
package team.visceral.organellium.worldgen.api;

/**
 * Interfaz del motor de luz.
 *
 * <p>Define el contrato para calcular la luz de un chunk. Las implementaciones
 * pueden delegar a vanilla o proporcionar un motor propio.
 *
 * <p>Ver ADR 0008 para el diseno completo.
 */
public interface LightEngine {

    /**
     * Calcula la luz de un chunk.
     *
     * @param chunkId el ID del chunk
     * @return true si la luz se calculo correctamente
     */
    boolean calculateLight(long chunkId);

    /**
     * Verifica si el motor esta disponible.
     *
     * @return true si el motor esta disponible
     */
    boolean isAvailable();
}
