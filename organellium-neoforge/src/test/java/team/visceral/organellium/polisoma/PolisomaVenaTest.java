// [DELTA] Organellium (2026-10-28) - Module: neoforge - POLISOMA: PUERTA DE LA FORMA Y DEL ORDEN.
//
// Lo que se afirma (y por que cada cosa):
//   1. MISMO SEED => MISMA VENA, bit a bit. Contrato (a) de ADR-0023 s2: es lo que sostiene el
//      protocolo `--regen` y la repeticion de los A/B.
//   2. EL CONTENIDO ES FUNCION DE (x,z,seed): se recalcula desde cero y sale igual, y un seed
//      distinto mueve la vena (si no, el seed no estaria haciendo nada).
//   3. LA CLAVE DE ORDEN ES TOTAL Y DETERMINISTA y ORDENA: `(paso, featureIdx, subOrden)` crece
//      con cada campo, nunca es negativa (negativa = `VACIA` en el resolutor, y una `VACIA` se
//      pierde) y se RECHAZA fuera de rango en vez de deformarse. Una clave deformada no da error:
//      da orden equivocado, que es peor. (x_x)
//   4. El merge de vanilla se respeta: ninguna esfera sobreviviente esta CONTENIDA en otra.
//
// NO se compara contra vanilla: la CBRNG no es el `WorldgenRandom` de Mojang y no tiene que serlo
// (ley L11-12). La igualdad con el camino secuencial se prueba en `PolisomaResolucionTest`. (o_o)
package team.visceral.organellium.polisoma;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PolisomaVenaTest {

    private static final int MIN_Y = -64;
    private static final int GEN_DEPTH = 384;

    private static double[] esferas(long semilla, int ox, int oy, int oz, int size) {
        long clave = PolisomaVena.clave(semilla, ox, oy, oz, size, 2);
        return PolisomaVena.esferas(PolisomaVena.describir(clave, ox, oy, oz, size), clave);
    }

    @Test
    void mismoSeedMismaVena() {
        double[] a = esferas(1234L, 16, 32, -48, 9);
        double[] b = esferas(1234L, 16, 32, -48, 9);
        assertTrue(a.length > 0, "una vena de size 9 no puede quedarse sin esferas");
        assertTrue(java.util.Arrays.equals(a, b), "la misma entrada dio otra vena");
    }

    @Test
    void otroSeedOtraVena() {
        double[] a = esferas(1234L, 16, 32, -48, 9);
        double[] b = esferas(1235L, 16, 32, -48, 9);
        assertFalse(java.util.Arrays.equals(a, b),
                "dos seeds distintos dieron la MISMA vena: el seed no se esta usando");
    }

    @Test
    void elContenidoEsFuncionDeLasCoordenadas() {
        // El coral direcciona celdas por (x,z): el chunk (2,-3) tiene que dar lo mismo se pida
        // cuando se pida y venga de donde venga. (o_o)
        int[][] chunks = {{0, 0}, {2, -3}, {-7, 5}, {31, -31}};
        for (int[] c : chunks) {
            int ox = c[0] * 16 + 8;
            int oz = c[1] * 16 + 8;
            double[] primero = esferas(777L, ox, 24, oz, 9);
            double[] segundo = esferas(777L, ox, 24, oz, 9);
            assertTrue(java.util.Arrays.equals(primero, segundo),
                    "chunk (" + c[0] + "," + c[1] + ") no es reproducible");
        }
    }

    @Test
    void laClaveDistingueOrigenTamanioYTargets() {
        long base = PolisomaVena.clave(1L, 2, 3, 4, 9, 2);
        assertNotEquals(base, PolisomaVena.clave(2L, 2, 3, 4, 9, 2), "la semilla no entra");
        assertNotEquals(base, PolisomaVena.clave(1L, 9, 3, 4, 9, 2), "el origen X no entra");
        assertNotEquals(base, PolisomaVena.clave(1L, 2, 9, 4, 9, 2), "el origen Y no entra");
        assertNotEquals(base, PolisomaVena.clave(1L, 2, 3, 9, 9, 2), "el origen Z no entra");
        assertNotEquals(base, PolisomaVena.clave(1L, 2, 3, 4, 10, 2), "el size no entra");
        assertNotEquals(base, PolisomaVena.clave(1L, 2, 3, 4, 9, 3),
                "el numero de targets no entra");
    }

    @Test
    void elMergeNoDejaEsferasContenidas() {
        long clave = PolisomaVena.clave(9L, 8, 0, 8, 33, 2);
        double[] esferas = PolisomaVena.esferas(
                PolisomaVena.describir(clave, 8, 0, 8, 33), clave);
        int n = esferas.length / PolisomaVena.CAMPOS;
        assertTrue(n > 0, "el merge anulo TODAS las esferas");
        assertTrue(n <= 33, "salieron mas esferas que el size");
        for (int a = 0; a < n; a++) {
            double r = esferas[a * PolisomaVena.CAMPOS + 3];
            assertTrue(r > 0.0, "radio no positivo en la esfera " + a + ": " + r);
            for (int b = 0; b < n; b++) {
                if (a == b) {
                    continue;
                }
                double dx = esferas[a * PolisomaVena.CAMPOS] - esferas[b * PolisomaVena.CAMPOS];
                double dy = esferas[a * PolisomaVena.CAMPOS + 1]
                        - esferas[b * PolisomaVena.CAMPOS + 1];
                double dz = esferas[a * PolisomaVena.CAMPOS + 2]
                        - esferas[b * PolisomaVena.CAMPOS + 2];
                double rb = esferas[b * PolisomaVena.CAMPOS + 3];
                double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
                assertTrue(!(d + r <= rb + 1.0e-9),
                        "la esfera " + a + " sigue contenida en la " + b + " tras el merge");
            }
        }
    }

    @Test
    void lasCeldasDeLaVenaSeQuedanDentroDeLaCajaYDelMundo() {
        long clave = PolisomaVena.clave(31L, 40, 20, -56, 9, 2);
        PolisomaVena.Vena vena = PolisomaVena.describir(clave, 40, 20, -56, 9);
        double[] esferas = PolisomaVena.esferas(vena, clave);
        PolisomaBuffer buffer = new PolisomaBuffer();
        int ofertas = PolisomaVena.ofrecer(vena, esferas, MIN_Y, MIN_Y + GEN_DEPTH, 0, 0,
                (x, y, z, orden) -> buffer.ofrecer(x, y, z, orden, 1));
        assertTrue(ofertas > 0, "la vena no ofrecio ni una celda");
        int minX = vena.k();
        int maxX = vena.k() + vena.j1();
        int minZ = vena.i1();
        int maxZ = vena.i1() + vena.j1();
        // Se revisan las secciones resueltas: toda celda tocada tiene que caer dentro de la caja
        // de clamp de `place` y del rango vertical del mundo. (mu_mu)
        for (PolisomaBuffer.SeccionResuelta s : buffer.resolver()) {
            for (int c = 0; c < PolisomaBuffer.CELDAS_SECCION; c++) {
                if (s.indices()[c] < 0) {
                    continue;
                }
                int x = (s.seccionX() << 4) + (c & 15);
                int z = (s.seccionZ() << 4) + ((c >> 4) & 15);
                int y = (s.seccionY() << 4) + (c >> 8);
                assertTrue(x >= minX && x <= maxX, "x=" + x + " fuera de [" + minX + "," + maxX + "]");
                assertTrue(z >= minZ && z <= maxZ, "z=" + z + " fuera de [" + minZ + "," + maxZ + "]");
                assertTrue(y >= MIN_Y && y < MIN_Y + GEN_DEPTH, "y=" + y + " fuera del mundo");
            }
        }
    }

    @Test
    void laClaveDeOrdenEsTotalYAscendente() {
        // Total: dentro de rango nunca es negativa (negativa = VACIA para el resolutor). (x_x)
        assertTrue(PolisomaVena.claveDeOrden(0, 0, 0) == 0, "el origen de la clave debe ser 0");
        assertTrue(PolisomaVena.claveDeOrden(0, 0, 1) > PolisomaVena.claveDeOrden(0, 0, 0));
        assertTrue(PolisomaVena.claveDeOrden(0, 1, 0) > PolisomaVena.claveDeOrden(0, 0, 65535),
                "un subOrden grande no puede adelantar a un featureIdx mayor");
        assertTrue(PolisomaVena.claveDeOrden(1, 0, 0) > PolisomaVena.claveDeOrden(0, 1023, 65535),
                "un paso posterior tiene que ganar a cualquier feature del paso anterior");
        // Y fuera de rango se RECHAZA (no se deforma en silencio). (o_O)
        assertEquals(-1, PolisomaVena.claveDeOrden(-1, 0, 0));
        assertEquals(-1, PolisomaVena.claveDeOrden(0, -1, 0));
        assertEquals(-1, PolisomaVena.claveDeOrden(0, 0, -1));
        assertEquals(-1, PolisomaVena.claveDeOrden(0, 1 << PolisomaVena.BITS_FEATURE, 0));
        assertEquals(-1, PolisomaVena.claveDeOrden(0, 0, 1 << PolisomaVena.BITS_SUBORDEN));
        assertEquals(-1, PolisomaVena.claveDeOrden(PolisomaVena.MAX_PASO, 0, 0));
    }

    @Test
    void laCajaDeLaVenaMasGrandeCabeEnLaClaveDeOrden() {
        // La comprobacion de `PolisomaP0` antes de emitir: si la caja no cupiera en `subOrden`,
        // las ofertas se rechazarian a mitad de la vena (geometria a medias). (x_x)
        long clave = PolisomaVena.clave(5L, 0, 10, 0, 64, 2);
        PolisomaVena.Vena vena = PolisomaVena.describir(clave, 0, 10, 0, 64);
        int celdas = PolisomaVena.celdasMaximas(vena);
        assertTrue(celdas > 0, "caja vacia para size 64");
        assertTrue(celdas < (1 << PolisomaVena.BITS_SUBORDEN),
                "la caja de size 64 (" + celdas + ") no cabe en " + PolisomaVena.BITS_SUBORDEN
                        + " bits de subOrden");
    }
}