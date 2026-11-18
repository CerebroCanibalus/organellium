// [DELTA] LUMINA 2.0 (2026-11-17) - puerta de la CONVERGENCIA (G5).
//
// Tres propiedades y nada mas:
//   1. el error NUNCA sube (si sube es un bug, no ruido);
//   2. un cambio de mundo entra ENTERO en un paso;
//   3. un frame barato no tira el trabajo anterior: lo promedia. (o_-)
package team.visceral.organellium.render.lighting.lib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ConvergenciaTest {

    private static final float OBJETIVO = 0.8125f;

    /** G5: el error baja en cada paso. Si sube una vez, la acumulacion esta mal. (o_-) */
    @Test
    void elErrorNuncaSube() {
        float[] valor = { 0.0f, 0.0f, 0.0f };
        float[] muestra = { OBJETIVO, OBJETIVO * 0.7f, OBJETIVO * 0.4f };
        double anterior = Convergencia.error(valor, muestra);
        for (int i = 0; i < 64; i++) {
            Convergencia.pasoTerna(valor, muestra, Convergencia.FRAMES_DEFECTO);
            double actual = Convergencia.error(valor, muestra);
            assertTrue(Convergencia.converge(anterior, actual),
                    "el error subio en el paso " + i + ": " + anterior + " -> " + actual);
            anterior = actual;
        }
        assertTrue(anterior < 0.10, "tras 64 pasos el error tiene que haber caido ~87 %: " + anterior);
    }

    /** La calidad se compra con tiempo: tras `frames` pasos el valor es el de `frames` muestras. (o_-) */
    @Test
    void laConvergenciaEquivaleAMuestrearEsaCantidadDeVeces() {
        float[] valor = { 0.0f, 0.0f, 0.0f };
        float[] muestra = { OBJETIVO, OBJETIVO, OBJETIVO };
        for (int i = 0; i < 32; i++) {
            Convergencia.pasoTerna(valor, muestra, 32);
        }
        // (1 - 1/32)^32 = 0,363 de la distancia inicial que queda
        float esperado = OBJETIVO * (1.0f - (float) Math.pow(31.0f / 32.0f, 32));
        assertEquals(esperado, valor[0], 2.0e-3f, "no es la media exponencial que dice ser");
    }

    /** Un cambio de mundo no acumula: entra entero en el sitio. (o_-) */
    @Test
    void elReinicioEntraEntero() {
        float[] valor = { 0.9f, 0.9f, 0.9f };
        float[] nuevo = { 0.1f, 0.1f, 0.1f };
        Convergencia.pasoTerna(valor, nuevo, Convergencia.FRAMES_REINICIO);
        assertEquals(0.1f, valor[0], 1.0e-6f, "el reinicio tiene que saltar, no promediar");
        assertTrue(Convergencia.peso(1) == 1.0f);
        assertTrue(Convergencia.peso(0) == 1.0f, "un presupuesto de 0 no puede dividir por cero");
    }

    /** Un frame BARATO alarga la convergencia; no la tira ni la empeora. (o_-) */
    @Test
    void unFrameBaratoNoTiraElTrabajo() {
        float[] caro = { 0.0f, 0.0f, 0.0f };
        float[] barato = { 0.0f, 0.0f, 0.0f };
        float[] muestra = { 1.0f, 1.0f, 1.0f };
        for (int i = 0; i < 32; i++) {
            Convergencia.pasoTerna(caro, muestra, 32);
        }
        for (int i = 0; i < 16; i++) {
            Convergencia.pasoTerna(barato, muestra, 32);
        }
        for (int i = 0; i < 16; i++) {
            Convergencia.pasoTerna(barato, muestra, 128);
        }
        assertTrue(barato[0] > 0.0f && barato[0] < caro[0], "el barato avanza menos, pero avanza");
        assertTrue(barato[0] > 0.5f * caro[0], "un cuarto de presupuesto no puede dejar la mitad");
    }

    /** Solo se PERSISTE lo que ya no se mueve: nunca se congela un valor a medias. (o_-) */
    @Test
    void soloSeGuardaLoQueYaNoSeMueve() {
        float[] viejo = { 0.5f, 0.5f, 0.5f };
        float[] quieto = { 0.5f, 0.5f, 0.5001f };
        float[] movido = { 0.6f, 0.5f, 0.5f };
        assertTrue(Convergencia.haConvergido(viejo, quieto, 1.0f / 255.0f), "esto ya no se mueve");
        assertFalse(Convergencia.haConvergido(viejo, movido, 1.0f / 255.0f), "esto todavia se mueve");
        assertEquals(32, Convergencia.pasosPara(32));
        assertEquals(1, Convergencia.pasosPara(0), "objetivo 0 tiene que degradar a 1 paso, no a 0");
    }
}
