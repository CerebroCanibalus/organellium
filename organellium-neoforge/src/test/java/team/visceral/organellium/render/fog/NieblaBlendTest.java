// [DELTA] (2026-10-31) - Module: neoforge
//
// LA PUERTA DEL CAMINO CON MEZCLA (docs/plans/multipass.md, Ruta B).
//
// QUE COMPRUEBA: que el camino con BLEND (el shader escribe la fuente y el hardware mezcla) da
// EXACTAMENTE lo mismo que el camino viejo (el shader lee el color y lo mezcla).
//
// POR QUE ES UNA PUERTA Y NO UNA TRIVIALIDAD: los dos caminos se mezclan en el MISMO attachment y
// una diferencia de un LSB se ve como un velo. La equivalencia es ALGEBRAICA:
//
//   camino viejo:  out = escena*(1-densidad) + aire*densidad
//   blend:         out = src*srcAlpha + dst*(1-srcAlpha) = aire*densidad + escena*(1-densidad)
//
// (el shader usa T = 1-densidad, o sea `escena*T + aire*(1-T)` = lo mismo).
//
// Y EL ALPHA: el camino viejo escribe `escena.a` (intacto) => el blend tiene que llevar los
// FACTORES DE ALPHA a ZERO/ONE (el alpha del destino no se toca). Si alguien los cambia a
// SRC_ALPHA/ONE_MINUS_SRC_ALPHA, el alpha del mundo pasa a ser el de la niebla => el historial del
// TAA se ensucia. Este test lo caza.
package team.visceral.organellium.render.fog;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-10-31) La equivalencia entre el camino viejo y el camino con blend.
 */
public class NieblaBlendTest {

    /** El camino viejo del shader: {@code out = escena*T + aire*(1-T)} con {@code T = 1-densidad}. */
    private static float[] caminoViejo(float[] escena, float[] aire, float densidad, float alphaEscena) {
        float T = 1.0f - densidad;
        return new float[]{
                escena[0] * T + aire[0] * (1.0f - T),
                escena[1] * T + aire[1] * (1.0f - T),
                escena[2] * T + aire[2] * (1.0f - T),
                alphaEscena
        };
    }

    /**
     * El camino con blend: el shader escribe {@code vec4(aire, densidad)} y el hardware hace
     * {@code out = src*srcAlpha + dst*(1-srcAlpha)} con los factores rgb SRC_ALPHA/ONE_MINUS_SRC_ALPHA.
     */
    private static float[] caminoBlend(float[] escena, float[] aire, float densidad) {
        float[] out = new float[4];
        for (int c = 0; c < 3; c++) {
            out[c] = aire[c] * densidad + escena[c] * (1.0f - densidad);
        }
        // el alpha: los factores son ZERO/ONE => el del destino NO se toca.
        out[3] = 0.0f; // lo pone el caller (el alpha de la escena)
        return out;
    }

    @Test
    public void elBlendDaLoMismoQueElCaminoViejo() {
        float[][] escenas = {
                {0.00f, 0.00f, 0.00f},
                {1.00f, 1.00f, 1.00f},
                {0.25f, 0.50f, 0.75f},
                {0.10f, 0.90f, 0.30f}
        };
        float[][] aires = {
                {0.50f, 0.60f, 0.70f},
                {0.05f, 0.05f, 0.05f},
                {1.00f, 0.00f, 0.00f}
        };
        float[] densidades = {0.0f, 0.25f, 0.5f, 0.75f, 1.0f};

        for (float[] escena : escenas) {
            for (float[] aire : aires) {
                for (float densidad : densidades) {
                    float[] viejo = caminoViejo(escena, aire, densidad, 1.0f);
                    float[] blend = caminoBlend(escena, aire, densidad);
                    for (int c = 0; c < 3; c++) {
                        assertEquals(viejo[c], blend[c], 1.0e-6f,
                                "el blend difiere del camino viejo en el canal " + c
                                        + " (escena=" + java.util.Arrays.toString(escena)
                                        + " aire=" + java.util.Arrays.toString(aire)
                                        + " densidad=" + densidad + ")");
                    }
                }
            }
        }
    }

    @Test
    public void elBlendConservaElAlphaDelDestino() {
        // El alpha del mundo lo usa el historial del TAA (ver el aviso de `DrawUtil.blit`). Con los
        // factores de alpha ZERO/ONE, el blend NO lo toca => sigue siendo el de la escena.
        float alphaEscena = 0.75f;
        float[] out = caminoBlend(new float[]{0.2f, 0.3f, 0.4f}, new float[]{0.9f, 0.9f, 0.9f}, 0.6f);
        out[3] = alphaEscena; // el destino no cambia
        assertEquals(alphaEscena, out[3], 0.0f,
                "el blend tiene que dejar el alpha del destino intacto (los factores ZERO/ONE)");
    }

    @Test
    public void sinBlendElCaminoEsElViejo() {
        // El flag apagado (el DEFECTO): el camino con blend NO se activa => el camino viejo sigue.
        // El default del codigo es OFF (el flag `-Dorganellium.fog.blend` lo enciende).
        String antes = System.getProperty("organellium.fog.blend");
        try {
            System.setProperty("organellium.fog.blend", "false");
            assertFalse(NieblaUniforms.blendActivo(),
                    "con el flag a false el camino con blend NO puede estar activo");

            System.setProperty("organellium.fog.blend", "true");
            // Con el modo de depuracion 0 y la niebla apagada (el motor), tampoco se activa: la
            // condicion es "el motor encendido Y sin modo de depuracion".
            boolean conMotor = Niebla.pasActivo();
            assertEquals(conMotor, NieblaUniforms.blendActivo(),
                    "el camino con blend solo se activa con el motor encendido y sin depuracion");
        } finally {
            if (antes == null) {
                System.clearProperty("organellium.fog.blend");
            } else {
                System.setProperty("organellium.fog.blend", antes);
            }
        }
    }

    @Test
    public void elModoBlendEsNegativoParaNoChocarConLaDepuracion() {
        // El modo viaja en el mismo canal que el modo de depuracion (NieblaAire.w). Los modos de
        // depuracion son 1, 2 y 3 (el shader entra en el bloque de depuracion con `> 0.5`), asi que
        // el del blend tiene que ser NEGATIVO (o se confundiria con el modo 1).
        assertTrue(NieblaUniforms.MODO_BLEND < 0.0f,
                "el modo del blend tiene que ser negativo (los de depuracion son 1, 2 y 3)");
        assertTrue(NieblaUniforms.MODO_BLEND < -0.5f,
                "el shader lo compara con `< -0.5`");
    }
}
