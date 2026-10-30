// [DELTA] Gate de la segunda pasada del LOD (`SnapshotChunks`).
//
// QUE SE PRUEBA: que la celda tome el MAXIMO y el MINIMO de sus columnas (techo y suelo: el suelo es
// el canto que tapa el escalon entre celdas vecinas), que NO invente datos cuando falta un chunk
// (debe devolver false y dejar la celda VACIA), y que la frontera entre dos chunks se lea sin
// desplazarse una columna — el error clasico
// de indices en este tipo de rejilla.
package team.visceral.organellium.worldgen.gpu;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SnapshotChunksTest {

    @AfterEach
    void limpiar() {
        SnapshotChunks.limpiar();
    }

    /** Un chunk de prueba con una altura por columna dada por una funcion simple. */
    private static short[] chunk(int base) {
        short[] t = new short[256];

        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                t[x + 16 * z] = (short) (base + x);
            }
        }

        return t;
    }

    /** La celda toma el maximo de sus columnas, no la primera ni la del centro. */
    @Test
    void laCeldaTomaElMaximoDeSusColumnas() {
        SnapshotChunks.registrarParaTest(0, 0, chunk(60));
        int[] salida = new int[2];

        // Celda de 4x4 en (0..3, 0..3): las alturas son 60+x, o sea 60..63 => techo 63, suelo 60.
        // [DELTA] (2026-10-30) EL SUELO ES LA PIEZA NUEVA: es el canto que tapa el escalon entre
        // celdas vecinas. Si sale igual que el techo, la malla vuelve a tener placas flotantes. (x_x)
        assertTrue(SnapshotChunks.muestrear(0, 0, 4, salida));
        assertEquals(63, salida[0]);
        assertEquals(60, salida[1]);

        // La misma celda desplazada 4 bloques: 64..67 => techo 67, suelo 64.
        assertTrue(SnapshotChunks.muestrear(4, 0, 4, salida));
        assertEquals(67, salida[0]);
        assertEquals(64, salida[1]);
    }

    /** Sin cobertura NO se inventa: el productor tiene que caer al campo. */
    @Test
    void sinCoberturaDevuelveFalse() {
        SnapshotChunks.registrarParaTest(0, 0, chunk(60));
        int[] salida = new int[2];

        // La celda (14..17) cruza al chunk (1,0), que no esta registrado.
        assertFalse(SnapshotChunks.muestrear(14, 0, 4, salida),
                "cruza a un chunk sin instantanea: la celda queda VACIA");
    }

    /** La frontera entre dos chunks contiguos se lee bien (no se desplaza una columna). */
    @Test
    void laFronteraEntreDosChunksSeLeeBien() {
        SnapshotChunks.registrarParaTest(0, 0, chunk(60));
        SnapshotChunks.registrarParaTest(1, 0, chunk(100));
        int[] salida = new int[2];

        // Celda de 4x4 enteramente en el chunk (1,0): alturas 100+x => 100..103 => 103.
        assertTrue(SnapshotChunks.muestrear(16, 0, 4, salida));
        assertEquals(103, salida[0]);
    }

    /** Una celda de 32 bloques abarca 2x2 chunks (o 3x3 en el borde) y aun asi acierta el maximo. */
    @Test
    void unaCeldaGrandeCubreVariosChunks() {
        SnapshotChunks.registrarParaTest(0, 0, chunk(60));
        SnapshotChunks.registrarParaTest(1, 0, chunk(60));
        SnapshotChunks.registrarParaTest(0, 1, chunk(60));
        SnapshotChunks.registrarParaTest(1, 1, chunk(60));
        int[] salida = new int[2];

        // 32x32 desde (0,0) => el maximo esta en x=15 de cada chunk => 60+15 = 75.
        assertTrue(SnapshotChunks.muestrear(0, 0, 32, salida));
        assertEquals(75, salida[0]);
    }
}
