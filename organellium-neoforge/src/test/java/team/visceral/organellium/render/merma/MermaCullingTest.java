// [DELTA] MERMA (2026-12-23) - Module: neoforge
// Gate del culling CPU de teselas: mismo convenio que lod_cull.csh (z en [0,1], seis planos).
// (o_-)
package team.visceral.organellium.render.merma;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MermaCullingTest {

    private static float[] identidad() {
        return new float[]{1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
    }

    @ParameterizedTest(name = "caja [{0},{1},{2}]..[{3},{4},{5}] visible={6}")
    @CsvSource({
            "0.2, 0.2, 0.2, 0.8, 0.8, 0.8, true",
            "-2.0, 0.0, 0.0, -1.5, 1.0, 1.0, false",
            "2.0, 0.0, 0.0, 3.0, 1.0, 1.0, false",
            "0.0, 2.0, 0.0, 1.0, 3.0, 1.0, false",
            "0.0, -3.0, 0.0, 1.0, -2.0, 1.0, false",
            "0.0, 0.0, -2.0, 1.0, 1.0, -0.5, false",
            "0.0, 0.0, 1.2, 1.0, 1.0, 2.0, false",
            "-1.0, -1.0, 0.0, 0.5, 0.5, 0.5, true",
            "0.0, 0.0, 0.999, 0.0, 0.0, 1.0, true"
    })
    void elFrustumCullaComoElKernel(float x0, float y0, float z0,
                                    float x1, float y1, float z1, boolean esperado) {
        boolean v = MermaCulling.visible(identidad(), x0, y0, z0, x1, y1, z1);
        if (esperado) {
            assertTrue(v, "deberia verse"); // (o_-)
        } else {
            assertFalse(v, "deberia quedar cullada");
        }
    }

    @Test
    void usaLaTraslacionDeLaMatrizYNoSoloLaIdentidad() {
        // traslacion en x de -10 (columna 3): el frustum pasa a cubrir x >= 9. (o_-)
        float[] mvp = identidad();
        mvp[12] = -10.0f;
        assertTrue(MermaCulling.visible(mvp, 9.5f, 0.0f, 0.2f, 10.5f, 1.0f, 0.8f));
        assertFalse(MermaCulling.visible(mvp, 8.0f, 0.0f, 0.2f, 8.4f, 1.0f, 0.8f));
    }
}
