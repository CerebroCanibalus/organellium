// [DELTA] (2026-10-30) - Module: neoforge
//
// EL CONTRATO DEL ANILLO DEL PASEADOR.
//
// Lo que se fija aqui NO es "que salgan las celdas" (eso lo hace cualquier bucle), es el ORDEN: el
// presupuesto se agota a mitad (una celda cuesta ~130 ms), asi que si el orden esta mal lo que falta
// es lo de al lado del jugador y el LOD se ve con un agujero pegado. Por eso el test comprueba que la
// distancia NUNCA decrece, no solo que esten todas. (o_O)
//
// No necesita el registro de bloques: es aritmetica pura.
package team.visceral.organellium.worldgen.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PaseadorCeldasTest {

    private static Set<Long> comoConjunto(int[] pares) {
        Set<Long> s = new HashSet<>();
        for (int i = 0; i < pares.length; i += 2) {
            s.add((((long) pares[i]) << 32) | (pares[i + 1] & 0xFFFFFFFFL));
        }
        return s;
    }

    /** Radio 0: solo el centro. (o_-) */
    @Test
    void elCentroEsUnaSolaCelda() {
        int[] a = PaseadorCeldas.anillo(10, 20, 0, 0);

        assertEquals(2, a.length, "un solo par");
        assertEquals(10, a[0]);
        assertEquals(20, a[1]);
    }

    /** El primer anillo son OCHO celdas y NO incluye el centro. (o_-) */
    @Test
    void elPrimerAnilloSonOcho() {
        int[] a = PaseadorCeldas.anillo(0, 0, 1, 1);

        assertEquals(16, a.length, "ocho pares");
        Set<Long> s = comoConjunto(a);
        assertEquals(8, s.size(), "sin repetidos");
        assertTrue(!s.contains(0L), "el centro no esta en el anillo 1..1");
    }

    /** El disco 0..1 son 9: el centro mas sus ocho vecinos. (o_-) */
    @Test
    void elDiscoIncluyeElCentro() {
        int[] a = PaseadorCeldas.anillo(0, 0, 0, 1);

        assertEquals(18, a.length, "nueve pares");
        assertEquals(9, comoConjunto(a).size());
    }

    /** El anillo es CUADRADO: radio 2 son 25 celdas (5x5), no un circulo. (o_-) */
    @Test
    void elAnilloEsCuadradoNoCircular() {
        int[] a = PaseadorCeldas.anillo(0, 0, 0, 2);

        assertEquals(25, comoConjunto(a).size(), "5x5");
    }

    /** Ninguna celda se repite, ni con radios grandes. (o_-) */
    @Test
    void noSeRepite() {
        int[] a = PaseadorCeldas.anillo(100, -300, 0, 6);
        Set<Long> s = comoConjunto(a);

        assertEquals(13 * 13, s.size(), "el disco 0..6 son 13x13");
        assertEquals(13 * 13 * 2, a.length, "pares planos");
    }

    /**
     * EL ORDEN ES EL CONTRATO: la distancia al centro nunca decrece. Si el paseador se queda sin
     * presupuesto a mitad, lo que falta es lo de fuera. (o_O)
     */
    @Test
    void vaDeCercaALejos() {
        int[] a = PaseadorCeldas.anillo(3, -7, 0, 5);

        long anterior = -1;
        for (int i = 0; i < a.length; i += 2) {
            long dx = a[i] - 3L;
            long dz = a[i + 1] + 7L;
            long d2 = dx * dx + dz * dz;
            assertTrue(d2 >= anterior, "la distancia no puede decrecer (i=" + i + ": "
                    + d2 + " < " + anterior + ")");
            anterior = d2;
        }
    }

    /** Un radio invertido no es un error: es un anillo vacio. (o_-) */
    @Test
    void radioInvertidoEsVacio() {
        assertEquals(0, PaseadorCeldas.anillo(0, 0, 3, 1).length);
    }

    /** El centro se desplaza de verdad (y con negativos: `-5 >> 5` no es `-5 / 32`). (o_-) */
    @Test
    void elCentroSeDesplazaConNegativos() {
        int[] a = PaseadorCeldas.anillo(-5, 7, 0, 1);
        Set<Long> s = comoConjunto(a);

        assertEquals(9, s.size());
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                long k = (((long) (-5 + dx)) << 32) | ((7 + dz) & 0xFFFFFFFFL);
                assertTrue(s.contains(k), "falta la celda (" + (-5 + dx) + "," + (7 + dz) + ")");
            }
        }
    }
}
