// [DELTA] MERMA (2026-12-23) - Module: neoforge
// Gate de la luz lejana por VOLUMEN (BFS sobre el aire del heightfield): una loma baja se rodea
// por arriba, una alta tapa, un emisor enterrado no alumbra, y un emisor FUERA de la tesela
// respeta el muro del anillo de relleno (alturaExterna). (o_-)
package team.visceral.organellium.render.merma;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.function.IntBinaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MermaLuzVolumenTest {

    private static final int N = 8;
    private static final int PASO = 2;

    private static int[] llanura(int y) {
        int[] topes = new int[(N + 1) * (N + 1)];
        Arrays.fill(topes, y);
        return topes;
    }

    @ParameterizedTest(name = "cresta={0} alumbra_detras={1}")
    @CsvSource({
            "66, true",
            "80, false"
    })
    void laCrestaSeRodeaPorArribaSiElNivelLlega(int cresta, boolean alumbra) {
        int[] topes = llanura(64);
        // nodos de rejilla 3 y 4 (x = 70, 72) en todas las z: cresta interpolada en i=2..4. (o_-)
        for (int j = 0; j <= N; j++) {
            topes[3 + (N + 1) * j] = cresta;
            topes[4 + (N + 1) * j] = cresta;
        }
        int[] em = new int[]{67, 67, 64, 15};
        byte[] luz = MermaFuente.luzDeEmisores(em, 64, 64, PASO, N, topes);
        if (alumbra) {
            assertNotNull(luz, "la luz debe pasar por encima de la cresta baja");
            assertTrue((luz[5 + N * 1] & 0xFF) > 0, "celda detras de la cresta");
        } else {
            assertTrue(luz == null || (luz[5 + N * 1] & 0xFF) == 0,
                    "una cresta de 16 bloques tapa la luz");
        }
    }

    @Test
    void elEmisorEnterradoNoAlumbraLaSuperficie() {
        int[] topes = llanura(64);
        int[] em = new int[]{70, 70, 20, 15};
        assertNull(MermaFuente.luzDeEmisores(em, 64, 64, PASO, N, topes),
                "emisor bajo el techo de su columna = no visible"); // (o_-)
    }

    @Test
    void elEmisorExternoRespetaElMuroDelAnilloDeRelleno() {
        int[] topes = llanura(64);
        int[] em = new int[]{58, 67, 64, 15}; // fuera de la tesela [64..80): celda relleno centro 59. (o_-)
        IntBinaryOperator sinMuro = (x, z) -> 64;
        IntBinaryOperator conMuro = (x, z) -> (x >= 60 && x < 64) ? 80 : 64;
        byte[] a = MermaFuente.luzDeEmisores(em, 64, 64, PASO, N, topes, sinMuro);
        byte[] b = MermaFuente.luzDeEmisores(em, 64, 64, PASO, N, topes, conMuro);
        assertNotNull(a, "sin muro la luz entra desde el relleno");
        assertTrue((a[0 + N * 1] & 0xFF) > 0, "celda borde de la tesela alumbrada");
        assertTrue(b == null || (b[0 + N * 1] & 0xFF) == 0,
                "el muro del relleno (altura 80) tapa la luz externa");
        assertEquals(64, topes[0], "la tesela no se toca"); // (o_-)
    }
}
