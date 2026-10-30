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

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;
import team.visceral.organellium.worldgen.lod.LodSeccion;
import team.visceral.organellium.worldgen.lod.PaletaLod;
import team.visceral.organellium.worldgen.lod.Voxel;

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
    public static Contadores extraer(LodSeccion seccion, int cx, int cy, int cz,
                               PalettedContainer<BlockState> destino) {
        int baseX = cx * 16;
        int baseY = cy * 16;
        int baseZ = cz * 16;

        // 1) PALETA: ids de bloque -> indice, en el orden en que aparecen. LinkedHashMap para que
        //    el orden sea estable (una paleta que cambia de orden entre llamadas da hashes distintos
        //    y el chunk se reescribe sin necesidad). (o_-)
        java.util.LinkedHashMap<Integer, Integer> indiceDe = new java.util.LinkedHashMap<>();
        int[] ids = new int[4096];

        int noAire = 0;
        int ticking = 0;
        int tickingFluido = 0;

        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    long v = seccion.obtener(baseX + x, baseY + y, baseZ + z);
                    int bloque = Voxel.bloque(v);
                    Integer p = indiceDe.get(bloque);
                    if (p == null) {
                        p = indiceDe.size();
                        indiceDe.put(bloque, p);
                    }
                    // EL REINDEXADO: contenedor (y<<8)|(z<<4)|x, NO el de LodSeccion. (x_x)
                    ids[(y << 8) | (z << 4) | x] = p;

                    // CUENTAS: la regla de LevelChunkSection.recalcBlockCounts (B5). (o_-)
                    BlockState estado = PaletaLod.estado(bloque);
                    net.minecraft.world.level.material.FluidState fluido = estado.getFluidState();
                    if (!estado.isEmpty()) {
                        noAire += 1;
                        if (estado.isRandomlyTicking()) ticking += 1;
                    }
                    if (!fluido.isEmpty()) {
                        noAire += 1;
                        if (fluido.isRandomlyTicking()) tickingFluido += 1;
                    }
                }
            }
        }

        java.util.List<BlockState> estados = new java.util.ArrayList<>(indiceDe.size());
        for (Integer bloque : indiceDe.keySet()) {
            estados.add(PaletaLod.estado(bloque));
        }

        // 2) SECCION UNIFORME (un solo bloque, tipicamente todo aire): 0 bits, sin longs. Hay que
        //    atajarlo ANTES de calcular el ancho: bitsDe(1) da 0 y dividir por 0 revienta. (x_x)
        int[] ninguno = new int[] {0};
        if (estados.size() == 1) {
            OrganelliumCoralEscritura.Empaquetado uniforme = new OrganelliumCoralEscritura.Empaquetado(
                    1, 1, 1, 0, 0, null, new int[] {0}, ninguno, ninguno, ninguno, ninguno);
            OrganelliumCoralEscritura.instalarEn(destino, estados, uniforme, 0);
            return new Contadores(noAire, ticking, tickingFluido); // B5: contado en el bucle (o_-)
        }

        // 3) EMPAQUETADO: el ancho sale de bitsDe(), que es lo que vanilla SERIALIZA. Un ancho
        //    "minimo" propio corrompe el chunk al guardarse (landmine de instalarEn). (o_O)
        int bits = OrganelliumCoralEscritura.bitsDe(estados.size());
        int valoresPorLong = 64 / bits;
        int longs = (4096 + valoresPorLong - 1) / valoresPorLong;
        long[] raw = new long[longs];
        long mascara = (1L << bits) - 1L;

        for (int i = 0; i < 4096; i++) {
            int li = i / valoresPorLong;
            int off = (i % valoresPorLong) * bits;
            raw[li] |= ((long) ids[i] & mascara) << off;
        }

        // 4) INSTALACION: la MISMA ruta que usa el coral (instalarEn). Si manana cambia el formato,
        //    cambia en un sitio y no en dos que se desincronizan. (⌒‿⌒)
        OrganelliumCoralEscritura.Empaquetado e = new OrganelliumCoralEscritura.Empaquetado(
                1, 1, 1, bits, longs, raw, new int[] {-1}, ninguno, ninguno, ninguno, ninguno);
        OrganelliumCoralEscritura.instalarEn(destino, estados, e, 0);
        return new Contadores(noAire, ticking, tickingFluido); // B5: contado en el bucle (o_-)
    }

    /**
     * Las cuentas que vanilla espera en la seccion, tal como las calcula
     * {@code LevelChunkSection.recalcBlockCounts}. (o_-)
     *
     * <p>La regla NO es "cuenta los no-aire": un bloque suma en {@code noAire} si
     * {@code !isEmpty()}, y suma OTRA VEZ si su fluido no esta vacio => **el agua cuenta dos
     * veces**. Y NeoForge usa {@code isEmpty()} (no {@code isAir()}). (x_x)</p>
     */
    public record Contadores(int noAire, int ticking, int tickingFluido) {
    }
}
