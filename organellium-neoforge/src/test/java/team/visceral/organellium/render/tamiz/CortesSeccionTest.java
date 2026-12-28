// [DELTA] TAMIZ GPU-100 (2026-12-28) - Module: neoforge
package team.visceral.organellium.render.tamiz;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] TAMIZ GPU-100 (2026-12-28): el reparto de secciones grandes en partes
 * (`ExtraccionMalla.calcularCortes`). Cada parte debe caber en el tope por capa. (^o^)
 */
class CortesSeccionTest {

    @ParameterizedTest(name = "opaco={0} trans={1} max={2} partes={3}")
    @CsvSource({
            "0, 0, 8192, 1",
            "1, 0, 8192, 1",
            "2, 0, 8192, 1",
            "3, 0, 8192, 2",
            "1, 1, 8192, 1",
            "2, 2, 8192, 1",
            "3, 3, 8192, 2",
            "0, 3, 8192, 2"
    })
    void elRepartoCubreLaSeccionYRespetaElTope(int qOpacoBloque, int qTransBloque, int max, int partes) {
        boolean transComoA = qOpacoBloque == 0 && qTransBloque > 0;
        int[] qa = new int[ExtraccionMalla.BLOQUES];
        int[] qb = new int[ExtraccionMalla.BLOQUES];
        for (int b = 0; b < ExtraccionMalla.BLOQUES; b++) {
            // si no hay opacos, el job trata lo TRANSLUCENT como capa A (transComoA)
            qa[b] = transComoA ? 0 : qOpacoBloque;
            qb[b] = qTransBloque;
        }
        int[] cortes = ExtraccionMalla.calcularCortes(qa, qb, transComoA, max);
        assertNotNull(cortes, "debe repartir");
        assertEquals(partes * 2, cortes.length, "numero de partes");
        int esperado = 0;
        for (int p = 0; p < cortes.length; p += 2) {
            assertEquals(esperado, cortes[p], "sin huecos entre partes");
            assertTrue(cortes[p] < cortes[p + 1], "rango no vacio");
            esperado = cortes[p + 1];
            int sumaA = 0;
            int sumaB = 0;
            for (int b = cortes[p]; b < cortes[p + 1]; b++) {
                sumaA += transComoA ? qb[b] : qa[b];
                sumaB += transComoA ? 0 : qb[b];
            }
            assertTrue(sumaA <= max, "capa A de la parte " + p + " = " + sumaA + " > " + max);
            assertTrue(sumaB <= max, "capa B de la parte " + p + " = " + sumaB + " > " + max);
        }
        assertEquals(ExtraccionMalla.BLOQUES, esperado, "cubre toda la seccion");
    }

    @ParameterizedTest(name = "bloque={0} max={1}")
    @CsvSource({
            "500, 499",
            "8193, 8192",
            "1, 0"
    })
    void unBloqueQueNoCabeNoSeReparte(int quadsBloque, int max) {
        int[] qa = new int[ExtraccionMalla.BLOQUES];
        int[] qb = new int[ExtraccionMalla.BLOQUES];
        qa[7] = quadsBloque;
        assertNull(ExtraccionMalla.calcularCortes(qa, qb, false, max), "un bloque > tope no tiene reparto");
    }

    @ParameterizedTest(name = "cuantos={0} quadsBloque={1} max={2}")
    @CsvSource({
            "4096, 64, 64",
            "4096, 1, 16"
    })
    void demasiadasPartesSeRechazan(int cuantos, int quadsBloque, int max) {
        int[] qa = new int[ExtraccionMalla.BLOQUES];
        int[] qb = new int[ExtraccionMalla.BLOQUES];
        for (int b = 0; b < cuantos; b++) {
            qa[b] = quadsBloque;
        }
        // con max=64 y 64 quads/bloque => 1 bloque por parte; con max=16 y 1 quad => 16 bloques
        // por parte: 4096 y 256 partes respectivamente, ambas > MAX_JOBS (16) => null.
        assertNull(ExtraccionMalla.calcularCortes(qa, qb, false, max), "mas partes que MAX_JOBS");
    }
}
