// [DELTA] Organellium (2026-10-18) - Module: worldgen/cellbounds
//
// CONTRATO DUCK: "el beardifier vale exactamente 0 dentro de esta caja?".
//
// POR QUE ES LA PIEZA QUE DECIDE TODO: el `Beardifier` real aporta `[-inf,+inf]` a las cotas, y el
// arbol de densidad lo SUMA => el infinito se propaga hacia arriba y contamina el arbol ENTERO.
// Medido (sonda, 2026-10-18): 99,4% de las celdas sin veredicto y solo 0,5% salteable con el
// Beardifier como desconocido; `Beardifier` era el UNICO nodo desconocido del histograma (612 de 612
// chunks). Acotarlo es la diferencia entre que el mecanismo exista o no.
//
// LA IDEA: el beardifier solo puede influir cerca de sus piezas. `BeardifierBoundsMixin` calcula un
// AABB que contiene todas las piezas (±12, el halo de vanilla) + los `JigsawJunction` (±12). Si la
// celda cae FUERA del AABB => ninguna pieza la toca => aporta 0 EXACTO (no una cota: cero).
//
// OJO CON LA SEGURIDAD: si otro mod mete mixins en `Beardifier.compute`, el AABB deja de describir la
// funcion. Para eso esta el guard de `BeardifierBoundsMixin` (mismo patron que FastChunkGen): ante la
// duda, el AABB pasa a ser el MUNDO ENTERO y `zeroIn` devuelve false siempre. Conservador, nunca
// incorrecto (^o^)
package team.visceral.organellium.worldgen.cellbounds;

public interface IBeardBounds {

    /** true si NINGUNA pieza del beardifier puede tocar esta caja (=> el beardifier vale 0 exacto). */
    boolean organellium$zeroIn(int minX, int minY, int minZ, int maxX, int maxY, int maxZ);
}
