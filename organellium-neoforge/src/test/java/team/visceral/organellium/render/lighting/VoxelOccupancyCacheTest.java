// [DELTA] P8 (2026-10-21): LA INVALIDACION DE LA CACHE DE LA GRILLA (el bug de las coordenadas).
//
// QUE VERIFICA (el bug que dio el General el 2026-10-21):
//   "mapea las sombras perfectamente del terreno GENERADO previamente, pero no la de bloques que
//    coloco yo" => la luz atravesaba los bloques que el jugador ponia, pero el terreno generado
//    sombreaba bien.
//
// LA CAUSA RAIZ: `VoxelOccupancy.invalidate(x,y,z)` espera coordenadas de BLOQUE (hace
// `blockToSectionCoord` por dentro), pero `VoxelOccupancyBuffer.refreshSection` la llamaba con
// coordenadas de SECCION => se invalidaba la seccion 16x16x16 BLOQUES mas alla de la real => la
// cache real NUNCA se invalidaba => `copySection32` devolvia la grilla VIEJA => el bloque nuevo
// nunca entraba en la grilla => el march de oclusion no lo veia => LA LUZ LO ATRAVESABA (y la
// dinamica tambien: comparten el mismo march).
//
// POR QUE HACE FALTA UN TEST Y NO SOLO LA SONDA: la sonda `[FieldProbe]` compara la GPU contra el
// espejo de CPU: verifica que los dos lados DIGAN LO MISMO, no que digan lo correcto. Los dos
// lados estaban de acuerdo (con el dato viejo) => 0 desajustes y el bug vivo. Este test verifica
// el CONTRATO de las coordenadas, que es lo que estaba roto.
//
// EL ALGORITMO PROBADO ES EL MISMO QUE CORRE EN EL JUEGO (`VoxelOccupancy`), no una copia.
package team.visceral.organellium.render.lighting;

import net.minecraft.core.SectionPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class VoxelOccupancyCacheTest {

    /**
     * EL CONTRATO: la API de BLOQUE y la de SECCION tienen que tocar la MISMA clave cuando las
     * coordenadas describen el mismo sitio.
     */
    @Test
    void laInvalidacionDeBloqueYLaDeSeccionTocanLaMismaClave() {
        int sx = -3;
        int sy = 5;
        int sz = 9;
        // El bloque (0..15 dentro de la seccion) y la seccion (-3,5,9) describen el MISMO sitio.
        assertEquals(VoxelOccupancy.cacheKeyOfBlock(sx * 16 + 7, sy * 16 + 15, sz * 16),
                VoxelOccupancy.cacheKeyOfSection(sx, sy, sz));
    }

    /**
     * EL ERROR QUE SE COMETIA (y que este test deja imposible): pasarle a la API de BLOQUE unas
     * coordenadas de SECCION invalida OTRA seccion (16x16x16 bloques mas alla) => la cache real
     * sobrevive => el cambio del mundo nunca se ve.
     */
    @Test
    void elErrorDeConfundirSeccionConBloqueInvalidaOtraSeccion() {
        int sx = -3;
        int sy = 5;
        int sz = 9;
        assertNotEquals(VoxelOccupancy.cacheKeyOfBlock(sx, sy, sz),
                VoxelOccupancy.cacheKeyOfSection(sx, sy, sz));
    }

    /** Las coordenadas negativas tambien (la caja de luz va a posiciones negativas). */
    @Test
    void lasCoordenadasNegativasTambienSeConvierten() {
        int sx = -4;
        int sy = -1;
        int sz = -7;
        assertEquals(SectionPos.asLong(sx, sy, sz),
                VoxelOccupancy.cacheKeyOfBlock(sx * 16, sy * 16, sz * 16));
        // El error que se cometia, con coordenadas negativas (las de la caja de luz).
        assertNotEquals(SectionPos.asLong(sx, sy, sz),
                VoxelOccupancy.cacheKeyOfBlock(sx, sy, sz));
    }
}
