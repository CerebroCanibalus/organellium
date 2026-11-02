// [DELTA] (2026-11-01) - Module: neoforge
//
// EL RESOLVEDOR DE SPRITES DEL LOD, EN SU PROPIO FICHERO.
//
// POR QUE EXISTE: la interfaz vivia dentro de `LodMalla` (el mesher de ALTURAS) y la implementa
// `AtlasLod`, que es del CLIENTE y la usa el camino NUEVO. Al retirar el mesher viejo se habria ido
// con el. Vive aparte tambien por una razon de lados: el atlas es de `Minecraft` y esta interfaz la
// ven los tests del worldgen sin cliente ni recursos (que pasan un resolutor fijo). (o_-)
package team.visceral.organellium.worldgen.gpu;

/**
 * Resuelve el rect de atlas de un material. Ver la cabecera del fichero.
 */
public interface ResolutorSprite {

    /**
     * @param material el material de la celda ({@link LodMateriales})
     * @param superior {@code true} para la cara de arriba, {@code false} para la pared
     * @return {u0, v0, u1, v1} en coordenadas del atlas, o {@code null} si no hay sprite
     */
    float[] rect(byte material, boolean superior);
}
