// [DELTA]
package team.visceral.organellium.worldgen.api;

/**
 * Abstraccion para ChunkPos que reduce la dependencia de vanilla.
 *
 * <p>Si vanilla cambia ChunkPos, solo se actualiza la implementacion de
 * esta abstraccion, no todo el codigo.
 *
 * <p>Ver ADR 0008 para el diseno completo.
 */
public interface ChunkPosRef {

    /**
     * Obtiene la coordenada X del chunk.
     *
     * @return la coordenada X
     */
    int getX();

    /**
     * Obtiene la coordenada Z del chunk.
     *
     * @return la coordenada Z
     */
    int getZ();

    /**
     * Obtiene el ID unico del chunk.
     *
     * @return el ID unico
     */
    long asLong();

    /**
     * Calcula la distancia de Chebyshev a otro chunk.
     *
     * @param other el otro chunk
     * @return la distancia de Chebyshev
     */
    int chebyshevDistanceTo(ChunkPosRef other);
}
