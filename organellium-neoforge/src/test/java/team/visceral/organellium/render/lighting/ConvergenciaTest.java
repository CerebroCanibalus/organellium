// [DELTA] LUMINA 2.0 (2026-11-19) - puerta **G5**: LA CONVERGENCIA ES MONOTONA.
//
// LA PUERTA (docs/plans/lumina-2.0.md, tabla de puertas): `||E_n - E_n-1||` decreciente en 32 frames.
// O sea: la media exponencial de la luz tiene que ACERCARSE al valor nuevo en cada paso. Un error que
// sube no es "estadistica": es una acumulacion mal hecha (un `peso` que se aplica dos veces, un
// reinicio que se cuela, un `nuevo` que se lee antes de estar listo).
//
// POR QUE ESTA PUERTA SE PUEDE CORRER SIN GPU: la clase `Convergencia` es pura aritmetica; lo que se
// juega aqui es la LEY del suavizado, no el dispositivo. La version con GPU (una antorcha que se
// enciende y 32 frames de captura) mide lo mismo mas el ruido del horneado.
//
// Y HAY UN CASO QUE TIENE QUE FALLAR: si el valor nuevo CAMBIA a mitad de la convergencia, el error
// tiene que subir y `converge` tiene que decir `false`. Sin ese caso, este fichero seria un test que
// nunca falla (regla 12 del proyecto: los tests que nunca fallan no prueban nada). (x_x)

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import team.visceral.organellium.render.lighting.lib.Convergencia;

class ConvergenciaTest {

    /** La terna de una muestra (irradiancia de los tres canales). */
    private static float[] terna(float r, float g, float b) {
        return new float[]{r, g, b};
    }

    /**
     * **G5**: con un objetivo CONSTANTE, los 32 pasos acercan y `converge` dice `true` en todos.
     *
     * <p>El error se mide contra el objetivo (lo que falta para llegar), no contra el paso anterior:
     * es la definicion que usa la puerta (`||E_n - E_n-1||` con `E` = error al objetivo).</p>
     */
    @Test
    void elErrorBajaEnLos32Pasos() {
        float[] viejo = terna(0.0f, 0.0f, 0.0f);
        float[] objetivo = terna(0.75f, 0.40f, 0.10f);

        double errorAnterior = Convergencia.error(viejo, objetivo);
        assertTrue(errorAnterior > 0.0, "el punto de partida tiene que estar lejos o no se mide nada");

        for (int frame = 1; frame <= Convergencia.FRAMES_DEFECTO; frame++) {
            Convergencia.pasoTerna(viejo, objetivo, Convergencia.FRAMES_DEFECTO);
            double errorActual = Convergencia.error(viejo, objetivo);
            assertTrue(Convergencia.converge(errorAnterior, errorActual),
                    "frame " + frame + ": el error SUBIO (" + errorAnterior + " -> " + errorActual
                            + "). La media exponencial no puede alejarse del objetivo");
            errorAnterior = errorActual;
        }
    }

    /**
     * **G5, el caso que tiene que fallar**: si el objetivo cambia a mitad, el error sube y `converge`
     * lo dice. Es lo que protege de un `nuevo` que se lee a medio construir.
     */
    @Test
    void unObjetivoQueSaltaAMitadRompeLaMonotonia() {
        float[] viejo = terna(0.0f, 0.0f, 0.0f);
        float[] primero = terna(0.75f, 0.40f, 0.10f);

        for (int i = 0; i < 16; i++) {
            Convergencia.pasoTerna(viejo, primero, Convergencia.FRAMES_DEFECTO);
        }
        double errorAntes = Convergencia.error(viejo, primero);

        float[] segundo = terna(0.05f, 0.90f, 0.95f);   // el objetivo se va al otro lado
        double errorDespues = Convergencia.error(viejo, segundo);

        assertTrue(errorDespues > errorAntes,
                "el caso de control tiene que ALEJARSE: si no, el test no prueba nada");
        assertFalse(Convergencia.converge(errorAntes, errorDespues),
                "un salto del objetivo tiene que romper la monotonia; si pasa, la puerta no sirve");
    }

    /**
     * Un frame suelto no mueve el valor (`peso(1) == 1`: se aplica entero) y `FRAMES_REINICIO` es 1.
     *
     * <p>Es el detalle que hace que "reabrir el mundo" no arrastre medio valor del frame anterior:
     * con `frames = 1` el valor nuevo se copia tal cual.</p>
     */
    @Test
    void unSoloFrameAplicaElValorEntero() {
        float[] viejo = terna(0.0f, 0.0f, 0.0f);
        float[] nuevo = terna(0.5f, 0.25f, 0.125f);
        Convergencia.pasoTerna(viejo, nuevo, Convergencia.FRAMES_REINICIO);
        for (int i = 0; i < 3; i++) {
            assertEquals(nuevo[i], viejo[i], 1.0e-6,
                    "con frames=1 la terna tiene que quedar EXACTAMENTE en el valor nuevo");
        }
    }
}
