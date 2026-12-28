// [DELTA] CULLING 2.0 (2026-12-20) - F0/F1/F6: puerta del contrato de visibilidad.
package net.vulkanmod.render.culling;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CullStateTest {

    private static final float[] IDENTIDAD_PLANOS = {
            1, 0, 0, 1,
            -1, 0, 0, 1,
            0, 1, 0, 1,
            0, -1, 0, 1,
            0, 0, 1, 0,
            0, 0, -1, 1
    };

    @ParameterizedTest
    @CsvSource({
            "0.0, 0.0, 0.5, true",
            "0.5, -0.5, 0.5, true",
            "2.0, 0.0, 0.5, false",
            "0.0, 2.0, 0.5, false",
            "0.0, 0.0, -0.5, false",
            "0.0, 0.0, 1.5, false"
    })
    void planosGribbHartmannConvencionDeLosKernels(double x, double y, double z, boolean esperado) {
        float[] planes = new float[24];
        FrustumPlanes.extract((float[]) null, planes); // sin datos: todo cero. (o_-)
        assertTrue(FrustumPlanes.visible(planes, -1, -1, -1, 1, 1, 1), "planos en cero no descartan");
        System.arraycopy(IDENTIDAD_PLANOS, 0, planes, 0, 24);
        assertEquals(esperado, FrustumPlanes.visible(planes, (float) x, (float) y, (float) z,
                (float) x, (float) y, (float) z));
    }

    @ParameterizedTest
    @CsvSource({
            "false, true, true, 0, 0, 0, true",
            "false, false, true, 0, 0, 0, true",
            "true, true, true, 0, 0, 0, true",
            "true, false, true, 0, 0, 0, true",
            "false, true, false, 10, 0, 0, false"
    })
    void desconocidoYConservadorSonVisibles(boolean conservador, boolean conPlanos, boolean hizValido,
                                            double bx, double by, double bz, boolean esperado) {
        try {
            VisibilityState.resetForTest();
            VisibilityState.setConservativeForTest(conservador);
            VisibilityState.setPlanesForTest(conPlanos, IDENTIDAD_PLANOS, 0, 0, 0);
            VisibilityState.setHizForTest(hizValido, 1);
            VisibilityState.setGraphFrameForTest(0);
            assertTrue(VisibilityState.sectionVisible(null), "sin seccion = visible");
            assertEquals(esperado, VisibilityState.boxVisibleWorld(bx, by, bz, bx + 1, by + 1, bz + 1));
            if (conservador) {
                assertFalse(VisibilityState.hizFresh(4), "conservador nunca usa Hi-Z");
            } else {
                assertEquals(hizValido, VisibilityState.hizFresh(1));
                assertFalse(VisibilityState.hizFresh(0), "edad 1 no es fresca para tope 0");
            }
        } finally {
            VisibilityState.resetForTest();
        }
    }

    @Test
    void frameDepthSelloYFrescura() {
        FrameDepth.resetForTest();
        assertFalse(FrameDepth.fresh(10, 1));
        float[] vp = new float[16];
        vp[0] = 1.0f;
        FrameDepth.publish(10, true, 320, 180, vp, 1.0, 2.0, 3.0, false, "");
        int gen = FrameDepth.generation();
        assertTrue(gen > 0);
        assertTrue(FrameDepth.valid());
        assertTrue(FrameDepth.fresh(10, 0));
        assertTrue(FrameDepth.esDelFrame(10), "esDelFrame exige el mismo frame");
        assertFalse(FrameDepth.esDelFrame(11));
        assertTrue(FrameDepth.fresh(11, 1));
        assertFalse(FrameDepth.fresh(12, 1));
        assertFalse(FrameDepth.fresh(9, 4), "no se acepta una profundidad del futuro");
        FrameDepth.publish(11, true, 320, 180, vp, 0.0, 0.0, 0.0, true, "shaderpack");
        assertTrue(FrameDepth.conservative());
        assertFalse(FrameDepth.valid(), "conservador = sin Hi-Z");
        assertFalse(FrameDepth.fresh(11, 4));
        FrameDepth.publish(11, true, 1, 1, vp, 0.0, 0.0, 0.0, false, "");
        assertEquals(gen + 2, FrameDepth.generation());
        FrameDepth.reset();
        assertFalse(FrameDepth.valid());
    }

    @Test
    void sondaCuentaYFormatoEfectivo() {
        CullProbe.limpiarParaTest();
        CullProbe.grafoVisitada();
        CullProbe.grafoVisitada();
        CullProbe.grafoVisible();
        CullProbe.grafoDesconocida();
        assertEquals(2L, CullProbe.visitadasParaTest());
        String linea = CullProbe.formatoLinea(2, 1, 0, "gpu");
        assertTrue(linea.contains("visitadas=2") && linea.contains("shader=gpu"));
        assertTrue(CullFlags.conservadorPorShader(true, true, true));
        assertTrue(CullFlags.conservadorPorShader(false, true, true));
        assertFalse(CullFlags.conservadorPorShader(false, true, false));
        assertFalse(CullFlags.conservadorPorShader(false, false, true));
        CullProbe.limpiarParaTest();
    }
}
