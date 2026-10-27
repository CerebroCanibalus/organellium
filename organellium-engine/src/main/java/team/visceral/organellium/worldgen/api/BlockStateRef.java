// [DELTA]
package team.visceral.organellium.worldgen.api;

/**
 * Abstraccion para BlockState que reduce la dependencia de vanilla.
 *
 * <p>Si vanilla cambia BlockState, solo se actualiza la implementacion de
 * esta abstraccion, no todo el codigo.
 *
 * <p>Ver ADR 0008 para el diseno completo.
 */
public interface BlockStateRef {

    /**
     * Verifica si el bloque es aire.
     *
     * @return true si el bloque es aire
     */
    boolean isAir();

    /**
     * Verifica si el bloque tiene fluido.
     *
     * @return true si el bloque tiene fluido
     */
    boolean hasFluid();

    /**
     * Verifica si el bloque es piedra (no aire, no fluido).
     *
     * @return true si el bloque es piedra
     */
    boolean isStone();

    /**
     * Obtiene el ID unico del estado de bloque.
     *
     * @return el ID unico
     */
    int getId();
}
