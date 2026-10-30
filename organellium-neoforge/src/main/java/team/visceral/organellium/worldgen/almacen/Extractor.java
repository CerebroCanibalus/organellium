// [DELTA] (2026-10-30) - Module: neoforge
//
// EL EXTRACTOR: del almacen al chunk. La UNICA puerta de salida hacia la CPU.
//
// ESQUELETO. La semantica esta en ExtractorTest; el cuerpo lo pone A1.
//
// POR QUE EXISTE: si no puedes devolverle los datos al juego SIN PERDIDA, nunca podras dejar de
// generar chunks. Este es el contrato que hace posible A7: el chunk se MATERIALIZA desde el
// almacen en vez de calcularse. Con D6 (1 bloque por voxel) la lectura es 1:1: los 4.096 bloques de
// la seccion de chunk salen de 4.096 voxels, sin expandir ni inventar detalle. (o_-)
//
// LA TRAMPA, Y ES GRANDE: los dos arrays NO se indexan igual.
//   - LodSeccion:      x | (z << 5) | (y << 10)   (X contiguo, lado 32)
//   - PalettedContainer: (y << 8) | (z << 4) | x  (X contiguo, lado 16, Y en lo alto)
// Copiar voxels con el mismo indice "porque los dos son cubos" produce terreno TRANSPUESTO que
// compila y no da error: se ve como cuevas donde habia montanas. Por eso el test compara bloque a
// bloque contra una funcion, no contra otro volcado. (o_O)
//
// LA OTRA TRAMPA (medida, `OrganelliumCoralEscritura.instalarEn:571`): el ancho en bits NO es libre.
// Al LEER, vanilla deduce la paleta del byte de bits; escribir 1, 2 o 3 bits hace que el lector
// construya otra paleta y el chunk se CORROMPE al guardarse. El ancho sale de
// `Strategy.SECTION_STATES.getConfiguration(...)`, que es lo mismo que hace el juego al serializar.
package team.visceral.organellium.worldgen.almacen;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;

import team.visceral.organellium.worldgen.lod.LodSeccion;

/**
 * Traduce una seccion del almacen a una seccion de chunk. Ver la cabecera del fichero.
 */
public final class Extractor {

    /** Secciones de chunk (16 bloques) por lado de una seccion del almacen (32 bloques). (^o^) */
    public static final int SECCIONES_POR_LADO = LodSeccion.LADO / 16;

    private Extractor() {
    }

    /**
     * Extrae la subseccion {@code (cx, cy, cz)} de {@code seccion} y la instala en {@code destino}.
     * Los indices {@code cx/cy/cz} van de 0 a {@link #SECCIONES_POR_LADO}-1.
     *
     * <p>El bloque local {@code (x, y, z)} de la subseccion es el voxel
     * {@code (cx*16 + x, cy*16 + y, cz*16 + z)} de la seccion, y va al indice
     * {@code (y << 8) | (z << 4) | x} del contenedor. (o_-)</p>
     */
    public static void extraer(LodSeccion seccion, int cx, int cy, int cz,
                               PalettedContainer<BlockState> destino) {
        throw new UnsupportedOperationException("A1: implementar extraer()");
    }
}
