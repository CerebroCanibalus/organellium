// [DELTA] (2026-10-31) - Module: neoforge
//
// LA SUPERFICIE DEL AGUA ES LA MISMA EN TODOS LOS NIVELES.
//
// POR QUE EXISTE ESTE TEST: el General reporto "una linea fina" en el borde del agua del LOD,
// recta como un borde de celda. La hipotesis era la cuantizacion del mip y esto la mide sin GPU:
// un oceano de verdad (piedra hasta 61, agua en 62, aire desde 63) mallado a nivel 0 y a nivel 1.
//
// LA CUENTA, que es la trampa: el voxel de nivel 0 es UN bloque, asi que su tapa cae en 63 (el
// techo del bloque de agua, que esta en 62). El voxel de nivel 1 son DOS bloques (62 y 63), y el
// mip se queda con el mas opaco de los ocho hijos, o sea el AGUA de 62: el voxel entero es agua y
// su tapa cae en 64. O sea que el agua SUBE un bloque al bajar de resolucion, y donde dos niveles
// se tocan (o donde el agua toca la orilla) aparece un escalon de un bloque: visto de canto, LA
// LINEA. (x_x)
//
// Y NO ES UN FALLO NUESTRO: es el mismo bug de Voxy, que lo arrastra sin arreglar en su repo y que
// la comunidad tapa con `Voxy-Seam-Fix` fijando la superficie del fluido al nivel del mar en el
// shader (`quad.basePoint.y = fluidSurfaceY - indentation`). La regla que se copia aqui es esa: la
// TAPA del agua no se dibuja donde acaba su voxel, se dibuja en el NIVEL DEL MAR.
//
// LO QUE NO SE TOCA: los costados. Siguen saliendo del voxel (62..64 a nivel 1). En el oceano no
// se emiten (el vecino tambien es agua) y en la orilla quedan dentro del terreno, que esta a 63 o
// mas: es exactamente lo que hace Voxy y por eso le funciona. (o_-)
package team.visceral.organellium.worldgen.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.List;

import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.almacen.Almacen;
import team.visceral.organellium.worldgen.gpu.LodMalla;

class AguaNivelMarTest {

    /** El nivel del mar del overworld: el agua ocupa el bloque 62 y su superficie es el plano 63. (o_-) */
    private static final int NIVEL_MAR = 63;

    @BeforeAll
    static void arrancarVanilla() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    /**
     * Un oceano de 2x2 chunks de ancho y 64 bloques de alto: piedra hasta 61, agua en 62, aire
     * desde 63. Los ocho hijos del nivel 1 (sx 0..1, sy 0..1, sz 0..1) quedan montados. (o_-)
     */
    private static Almacen oceano() {
        Almacen a = new Almacen(64L << 20);
        long piedra = Voxel.de(PaletaLod.id(Blocks.STONE.defaultBlockState()), 0, 0);
        long agua = Voxel.de(PaletaLod.id(Blocks.WATER.defaultBlockState()), 0, 0);

        for (int sx = 0; sx < 2; sx++) {
            for (int sz = 0; sz < 2; sz++) {
                for (int sy = 0; sy < 2; sy++) {
                    LodSeccion s = a.seccion(0, sx, sy, sz);

                    for (int y = 0; y < LodSeccion.LADO; y++) {
                        int absoluta = sy * LodSeccion.LADO + y;
                        long v = absoluta < 62 ? piedra : absoluta == 62 ? agua : Voxel.AIRE;

                        for (int z = 0; z < LodSeccion.LADO; z++) {
                            for (int x = 0; x < LodSeccion.LADO; x++) {
                                s.poner(x, y, z, v);
                            }
                        }
                    }
                }
            }
        }

        return a;
    }

    /**
     * La Y (absoluta, que es como la escribe `MallaAlmacen`) del quad HORIZONTAL mas alto.
     *
     * <p>OJO: no vale con el vertice mas alto de la malla. Las PAREDES de los costados de un voxel
     * de nivel 1 suben hasta 64 aunque su tapa este en 63, asi que el maximo de todas las Y daba 64
     * y parecia que el pin no funcionaba. MEDIDO 31-10: el pin SI estaba bien (la tapa salia en 63)
     * y el que mentia era esta medida. Se filtra por quad horizontal: los cuatro vertices a la
     * misma Y. (x_x)</p>
     */
    private static float techo(LodMalla.Malla m) {
        float max = Float.NEGATIVE_INFINITY;

        for (int q = 0; q < m.nVertices() / 4; q++) {
            float y0 = m.vertices().getFloat(q * 4 * LodMalla.BYTES_VERTICE + 4);
            boolean horizontal = true;

            for (int k = 1; k < 4; k++) {
                horizontal &= m.vertices().getFloat((q * 4 + k) * LodMalla.BYTES_VERTICE + 4) == y0;
            }

            if (horizontal) {
                max = Math.max(max, y0);
            }
        }

        return max;
    }

    /** La Y mas alta de TODOS los vertices (para cazar un costado que pasa del plano). (o_-) */
    private static float maxY(LodMalla.Malla m) {
        float max = Float.NEGATIVE_INFINITY;

        for (int v = 0; v < m.nVertices(); v++) {
            max = Math.max(max, m.vertices().getFloat(v * LodMalla.BYTES_VERTICE + 4));
        }

        return max;
    }

    /**
     * [DELTA] (2026-10-31) EL AGUA NO SUBE AL BAJAR DE NIVEL.
     *
     * <p>A nivel 0 la superficie cae en 63 (el techo del bloque de agua). A nivel 1 el voxel son
     * dos bloques y el mip se queda con el agua, asi que sin el pin la tapa caeria en <b>64</b>:
     * ese bloque de mas es el escalon que se ve como linea en el borde de dos niveles. (x_x)</p>
     *
     * <p>El test pide 63 en los dos: si el nivel 1 devuelve 64, el mensaje del fallo es la medida
     * del bug, no una opinion. (o_O)</p>
     */
    @Test
    void elAguaNoSubeAlBajarDeNivel() {
        Almacen a = oceano();

        LodSeccion fino = a.siExiste(0, 0, 1, 0);
        assertNotNull(fino, "el hijo de nivel 0 que contiene el agua");
        LodMalla.Malla m0 = MallaAlmacen.construir(List.of(fino), 100_000);
        assertNotNull(m0);
        assertEquals((float) NIVEL_MAR, techo(m0), "nivel 0: la superficie del agua esta en el nivel del mar");

        LodSeccion grueso = new LodSeccion(1, 0, 0, 0);
        assertEquals(8, Mips.reducir(a, grueso), "los ocho hijos del nivel 1");

        LodMalla.Malla m1 = MallaAlmacen.construir(List.of(grueso), List.of(grueso), 100_000, 0, NIVEL_MAR);
        assertNotNull(m1);
        assertEquals((float) NIVEL_MAR, techo(m1),
                "nivel 1: la MISMA superficie. Si sale 64, el agua sube un bloque y ese escalon es la linea");

        // Y EL VOXEL ENTERO SE RECORTA, no solo su tapa: si los COSTADOS siguen subiendo al techo
        // del voxel (64) queda un liston vertical de agua de un bloque POR ENCIMA de la superficie,
        // y eso se ve como una linea palida en cada orilla. MEDIDO 31-10 en la captura: 5g (sin
        // pin) limpio, 5i (con la tapa sola) con la linea en TODAS las orillas. (x_x)
        assertEquals((float) NIVEL_MAR, maxY(m1),
                "ningun vertice del agua por encima del plano: los costados tambien se recortan");
    }

    /**
     * [DELTA] (2026-10-31) LA TIERRA AL LADO DEL AGUA EMITE SU CARA (si no, la orilla es un agujero).
     *
     * <p>La culea solo miraba si el vecino era AIRE, asi que la cara de la piedra contra el agua NO
     * se emitia. Con las dos superficies al ras no se veia; en cuanto el agua se fija al nivel del
     * mar queda un bloque por debajo de la orilla y ese bloque es un AGUJERO con el cielo detras
     * (la linea palida de un pixel, MEDIDA 31-10 en la captura).</p>
     *
     * <p>LA CUENTA, para que no pueda pasar "casi": un voxel suelto da 6 quads (24 vertices). Con
     * agua pegada a su +X, la piedra conserva 6 (su cara contra el agua SE emite) y el agua aporta
     * 5 (la suya contra la piedra NO, la dibuja la piedra): <b>11 quads = 44 vertices</b>. Antes
     * eran 10 quads = 40. (o_O)</p>
     */
    @Test
    void laTierraAlLadoDelAguaEmiteSuCara() {
        LodSeccion s = new LodSeccion(0, 0, 1, 0);
        s.poner(0, 5, 0, Voxel.de(PaletaLod.id(Blocks.STONE.defaultBlockState()), 0, 0));
        s.poner(1, 5, 0, Voxel.de(PaletaLod.id(Blocks.WATER.defaultBlockState()), 0, 0));

        LodMalla.Malla m = MallaAlmacen.construir(List.of(s), List.of(s), 100_000);

        assertNotNull(m);
        assertEquals(44, m.nVertices(),
                "11 quads: la piedra conserva sus 6 caras (la de la orilla incluida) y el agua aporta 5");
    }

    /**
     * [DELTA] (2026-10-31) EL PIN NO SE COME EL AGUA QUE NO ESTA EN EL NIVEL DEL MAR.
     *
     * <p>Un estanque a 70 no se puede pegar a 63: seria un lago flotando en el aire. El guardia es
     * el CRUCE (el voxel tiene que contener el plano del nivel del mar), no la altura a secas.
     * (o_-)</p>
     */
    @Test
    void unEstanqueFueraDelNivelDelMarNoSePega() {
        Almacen a = new Almacen(64L << 20);
        long agua = Voxel.de(PaletaLod.id(Blocks.WATER.defaultBlockState()), 0, 0);

        LodSeccion s = a.seccion(0, 0, 2, 0);   // absolutas 64..95
        s.poner(0, 5, 0, agua);                 // absoluta 69: muy por encima del nivel del mar

        LodMalla.Malla m = MallaAlmacen.construir(List.of(s), List.of(s), 100_000, 0, NIVEL_MAR);

        assertNotNull(m);
        assertEquals(70.0f, techo(m), "un estanque a 70 se dibuja a 70: el pin solo cruza el nivel del mar");
    }
}
