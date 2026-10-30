// [DELTA] (2026-10-30) - Module: neoforge
//
// EL GATE DE LA SECCION: indice, contadores y clave.
//
// Lo que se prueba aqui es la aritmetica que puede estar mal EN SILENCIO: un indice que se solapa
// escribe dos voxels en el mismo sitio (un agujero en el terreno), un contador de octantes que
// miente hace que el culling se salte geometria (un trozo de mundo que desaparece), y una clave que
// colisiona devuelve la seccion equivocada (terreno de otro sitio pegado al lado). Ninguno de los
// tres da un error: los tres se ven como "se ve raro". (o_O)
package team.visceral.organellium.worldgen.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LodSeccionTest {

    /** El indice cubre los 32.768 voxels sin repetir ninguno. Si no, hay voxels inalcanzables. (x_x) */
    @Test
    void elIndiceEsBiyectivo() {
        boolean[] visto = new boolean[LodSeccion.VOLUMEN];
        int n = 0;

        for (int y = 0; y < LodSeccion.LADO; y++) {
            for (int z = 0; z < LodSeccion.LADO; z++) {
                for (int x = 0; x < LodSeccion.LADO; x++) {
                    int i = LodSeccion.indice(x, y, z);
                    assertTrue(i >= 0 && i < LodSeccion.VOLUMEN, "fuera de rango: " + i);
                    assertFalse(visto[i], "repetido en (" + x + "," + y + "," + z + "): " + i);
                    visto[i] = true;
                    n++;
                }
            }
        }

        assertEquals(LodSeccion.VOLUMEN, n);
    }

    /** X contiguo, Z despues, Y al final: es lo que hace lineal el barrido del mesher. (⌒‿⌒) */
    @Test
    void lasEsquinasCaenDondeDiceElOrden() {
        assertEquals(0, LodSeccion.indice(0, 0, 0));
        assertEquals(31, LodSeccion.indice(31, 0, 0));
        assertEquals(31 << 5, LodSeccion.indice(0, 0, 31));
        assertEquals(31 << 10, LodSeccion.indice(0, 31, 0));
        assertEquals(LodSeccion.VOLUMEN - 1, LodSeccion.indice(31, 31, 31));
    }

    /** Escribir en las 8 esquinas y leerlas: el caso donde un `+`/`|` mal puesto se ve. (o_-) */
    @Test
    void escribirYLeerEnLasOchoEsquinas() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        int[][] esquinas = {{0, 0, 0}, {31, 0, 0}, {0, 0, 31}, {31, 0, 31},
                            {0, 31, 0}, {31, 31, 0}, {0, 31, 31}, {31, 31, 31}};

        for (int i = 0; i < esquinas.length; i++) {
            int[] e = esquinas[i];
            s.poner(e[0], e[1], e[2], Voxel.de(i + 1, 0, 0));
        }

        for (int i = 0; i < esquinas.length; i++) {
            int[] e = esquinas[i];
            assertEquals(i + 1, Voxel.bloque(s.obtener(e[0], e[1], e[2])),
                    "esquina " + i);
        }

        assertEquals(8, s.noAire());
    }

    /** Un voxel por octante => 8 no-aire y la mascara completa. (o_-) */
    @Test
    void losOctantesCuentanLoQueToca() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        assertTrue(s.vacia());
        assertEquals(0, s.octantes());

        int[][] uno = {{1, 1, 1}, {17, 1, 1}, {1, 1, 17}, {17, 1, 17},
                       {1, 17, 1}, {17, 17, 1}, {1, 17, 17}, {17, 17, 17}};

        for (int i = 0; i < uno.length; i++) {
            int[] p = uno[i];
            assertEquals(i, LodSeccion.octante(p[0], p[1], p[2]), "octante de " + i);
            s.poner(p[0], p[1], p[2], Voxel.de(1, 0, 0));
            // La mascara es ACUMULATIVA: tras 0..i estan encendidos los i+1 primeros. (o_-)
            assertEquals((1 << (i + 1)) - 1, s.octantes(), "mascara tras " + i);
            assertEquals(i + 1, s.noAire());
        }

        // Volver a poner aire en un octante lo apaga: la mascara no miente. (x_x)
        s.poner(1, 1, 1, Voxel.AIRE);
        assertEquals(0b1111_1110, s.octantes());
        assertEquals(7, s.noAire());
    }

    /** Escribir el mismo valor dos veces no toca contadores (el voxelizador lo hace todo el rato). (o_-) */
    @Test
    void escribirElMismoValorNoDescuenta() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        long piedra = Voxel.de(1, 0, 0);

        s.poner(3, 4, 5, piedra);
        s.poner(3, 4, 5, piedra);
        assertEquals(1, s.noAire());

        // Cambiar de bloque sin pasar por aire tampoco. (o_-)
        s.poner(3, 4, 5, Voxel.de(2, 0, 0));
        assertEquals(1, s.noAire());
        assertEquals(1, s.octantes());
    }

    /** La clave distingue nivel y signo: dos secciones distintas no pueden caer en la misma entrada. (o_O) */
    @Test
    void laClaveDistingueNivelYSigno() {
        assertNotEquals(LodSeccion.clave(0, 1, 2, 3), LodSeccion.clave(1, 1, 2, 3));
        assertNotEquals(LodSeccion.clave(0, -1, 0, 0), LodSeccion.clave(0, 1, 0, 0));
        assertNotEquals(LodSeccion.clave(0, 0, -1, 0), LodSeccion.clave(0, 0, 1, 0));
        assertNotEquals(LodSeccion.clave(0, 0, 0, -1), LodSeccion.clave(0, 0, 0, 1));
        assertEquals(LodSeccion.clave(2, -5, 7, -9), LodSeccion.clave(2, -5, 7, -9));
        // Y la clave del constructor es la misma que la del estatico. (o_-)
        assertEquals(LodSeccion.clave(3, -1, 2, -3), new LodSeccion(3, -1, 2, -3).clave());
    }

    /** El nivel escala el lado en bloques y el origen. Nivel 0 = 32 bloques (2x2 chunks). (o_-) */
    @Test
    void elLadoDoblaConElNivel() {
        LodSeccion n0 = new LodSeccion(0, 1, 0, -1);
        assertEquals(32, n0.ladoBloques());
        assertEquals(1, n0.bloquesPorVoxel());
        assertEquals(32, n0.origenX());
        assertEquals(-32, n0.origenZ());

        assertEquals(64, new LodSeccion(1, 0, 0, 0).ladoBloques());
        assertEquals(128, new LodSeccion(2, 0, 0, 0).ladoBloques());
        assertEquals(4, new LodSeccion(2, 0, 0, 0).bloquesPorVoxel());
    }

    /**
     * EL CONTRATO DEL CAMINO B: en el nivel 0 un voxel es UN bloque. Si esto se rompe, el chunk
     * extraido del almacen sale a bloques de 4 y el mundo se ve de Lego. (o_O)
     */
    @Test
    void elNivelCeroEsUnBloquePorVoxel() {
        LodSeccion n0 = new LodSeccion(0, 0, 0, 0);
        assertEquals(1, n0.bloquesPorVoxel(), "nivel 0 = 1 bloque por voxel");
        assertEquals(LodSeccion.LADO, n0.ladoBloques(), "32 voxels de 1 bloque = 32 bloques");
        // Y el origen avanza de 32 en 32: dos secciones contiguas no se solapan ni dejan hueco. (o_-)
        assertEquals(32, new LodSeccion(0, 1, 0, 0).origenX());
        assertEquals(64, new LodSeccion(0, 2, 0, 0).origenX());
    }

    /** `seccionDe` en negativos: la division truncaria hacia cero y metería -1 en la seccion 0. (x_x) */
    @Test
    void laSeccionDeNegativosRedondeaHaciaAbajo() {
        assertEquals(0, LodSeccion.seccionDe(0, 0));
        assertEquals(0, LodSeccion.seccionDe(31, 0));
        assertEquals(1, LodSeccion.seccionDe(32, 0));
        assertEquals(-1, LodSeccion.seccionDe(-1, 0));
        assertEquals(-1, LodSeccion.seccionDe(-32, 0));
        assertEquals(-2, LodSeccion.seccionDe(-33, 0));
        assertEquals(-1, LodSeccion.seccionDe(-1, 1));
        assertEquals(1, LodSeccion.seccionDe(64, 1));
    }

    /** Las referencias: el almacen no puede desalojar lo que el mesher esta leyendo. (o_O) */
    @Test
    void lasReferenciasCuentan() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);

        assertEquals(1, s.retener());
        assertEquals(2, s.retener());
        assertFalse(s.soltar());
        assertTrue(s.soltar());
        assertEquals(0, s.refs());
        // Soltar de mas no deja refs negativas (un `--` sin suelo es un use-after-free esperando). (x_x)
        assertTrue(s.soltar());
        assertEquals(0, s.refs());
    }
}
