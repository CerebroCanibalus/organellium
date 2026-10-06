// [DELTA]
package team.visceral.organellium.worldgen.api;

/**
 * Abstraccion para SurfaceRule que reduce la dependencia de vanilla.
 *
 * <p>Si vanilla cambia SurfaceRule, solo se actualiza la implementacion de
 * esta abstraccion, no todo el codigo.
 *
 * <p>Ver ADR 0008 para el diseno completo.
 */
public interface SurfaceRuleRef {

    /**
     * Aplica la regla a un bloque.
     *
     * @param x la coordenada X del bloque
     * @param y la coordenada Y del bloque
     * @param z la coordenada Z del bloque
     * @return el estado de bloque resultante, o null si ninguna regla aplica
     */
    BlockStateRef tryApply(int x, int y, int z);
}
