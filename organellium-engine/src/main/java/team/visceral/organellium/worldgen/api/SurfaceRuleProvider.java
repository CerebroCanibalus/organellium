// [DELTA]
package team.visceral.organellium.worldgen.api;

/**
 * Interfaz del proveedor de reglas de superficie.
 *
 * <p>Define el contrato para obtener las reglas de superficie. Las
 * implementaciones pueden delegar a vanilla o proporcionar reglas propias.
 *
 * <p>Ver ADR 0008 para el diseno completo.
 */
public interface SurfaceRuleProvider {

    /**
     * Obtiene las reglas de superficie para un chunk.
     *
     * @param chunkX la coordenada X del chunk
     * @param chunkZ la coordenada Z del chunk
     * @return las reglas de superficie (opaco)
     */
    Object getRules(int chunkX, int chunkZ);

    /**
     * Aplica las reglas de superficie a un bloque.
     *
     * @param rules las reglas de superficie (opaco)
     * @param x la coordenada X del bloque
     * @param y la coordenada Y del bloque
     * @param z la coordenada Z del bloque
     * @return el estado de bloque resultante, o null si ninguna regla aplica
     */
    Object applyRules(Object rules, int x, int y, int z);

    /**
     * Verifica si el proveedor esta disponible.
     *
     * @return true si el proveedor esta disponible
     */
    boolean isAvailable();
}
