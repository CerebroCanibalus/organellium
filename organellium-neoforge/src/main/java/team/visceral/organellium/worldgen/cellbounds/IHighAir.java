// [DELTA] Organellium (2026-10-18) - Module: worldgen/cellbounds
//
// CONTRATO sobre el acuifero: las dos preguntas que el salteo de celdas necesita.
//
// POR QUE EL AIRE NECESITA ESTO (y por que NO alcanza la densidad): densidad NEGATIVA = aire *por
// densidad*, pero el acuifero puede meter AGUA ahi (bajo el nivel freatico). Saltear una celda
// creyendo que es aire cuando vanilla pone agua = terreno corrupto. `allHighAir` es la PRUEBA: si
// toda la caja esta por encima de todos los niveles de fluido relevantes, el acuifero no puede poner
// nada => aire de verdad.
//
// OJO: esto NO es el atajo por bloque que ya existe (`organellium.aquifer.highair`), que corre en
// `computeSubstance`. Son dos alcances distintos del mismo hecho: por bloque y por celda. La version
// por bloque tenia un agujero de correccion (F1b.24: devolvia aire donde vanilla devuelve piedra);
// se corrige en el mismo paso.
package team.visceral.organellium.worldgen.cellbounds;

public interface IHighAir {

    /**
     * true si TODA la caja [minX..minX+sizeXZ-1] x [minY..minY+sizeY-1] x [minZ..minZ+sizeXZ-1] esta
     * por encima de todos los niveles de fluido que el acuifero podria aplicar ahi.
     *
     * <p>Conservador: ante la duda devuelve false (no se saltea la celda).
     */
    boolean organellium$allHighAir(int minX, int minY, int minZ, int sizeXZ, int sizeY);

    /**
     * Replica el `shouldScheduleFluidUpdate` que vanilla habria dejado en el ULTIMO bloque de la celda
     * salteada. Sin esto, el post-procesado de fluidos del llamador (`markPosForPostprocessing`) ve un
     * flag que no corresponde: la celda estaria bien escrita y el flag mal, que es un bug silencioso.
     *
     * @param solid si la celda salteada era SOLIDA (en ese caso el flag va false)
     */
    void organellium$skippedCell(boolean solid, int lastX, int lastY, int lastZ);
}
