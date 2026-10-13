// [DELTA] DepthEdgeAA: tests puros del flag/umbrales y de la matricula de borde
// (sin Vulkan, sin LWJGL: DepthEdgeAA no carga MappedBuffer, esa vive en
// DepthEdgeUniforms). Son los mismos numeros que espeja depth_edge_present.fsh.
package net.vulkanmod.render.aa;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DepthEdgeAATest {

    @Test
    void flagMasterIsOffByDefaultInTestJvm() {
        // Kill-switch: la JVM de tests NO debe recibir el flag (mismo contrato que
        // GaussianAASampleLocationsTest).
        String v = System.getProperty(DepthEdgeAA.FLAG);
        assertTrue(v == null || !DepthEdgeAA.parseFlag(v),
                "el flag llego como true a la JVM de tests: " + v);
        assertFalse(DepthEdgeAA.flagOn(), "flagOn() debe ser false sin -D");
        assertFalse(DepthEdgeAA.active(), "el gate debe dar false sin flag");
    }

    @Test
    void parseFlagAcceptsTrueIgnoringCaseAndSpaces() {
        assertTrue(DepthEdgeAA.parseFlag("true"));
        assertTrue(DepthEdgeAA.parseFlag("TRUE"));
        assertTrue(DepthEdgeAA.parseFlag("  true  "));
        assertFalse(DepthEdgeAA.parseFlag("false"));
        assertFalse(DepthEdgeAA.parseFlag("1"));
        assertFalse(DepthEdgeAA.parseFlag("yes"));
        assertFalse(DepthEdgeAA.parseFlag(""));
        assertFalse(DepthEdgeAA.parseFlag(null));
    }

    @Test
    void backendGateDefaultsToGl() {
        // Con backend != vulkan la feature degrada a no-op aunque el flag este ON.
        String previous = System.getProperty("organellium.render.backend");
        try {
            System.clearProperty("organellium.render.backend");
            assertFalse(DepthEdgeAA.backendVulkan(), "default del flag backend = gl");

            System.setProperty("organellium.render.backend", "vulkan");
            assertTrue(DepthEdgeAA.backendVulkan());

            System.setProperty("organellium.render.backend", "VULKAN");
            assertTrue(DepthEdgeAA.backendVulkan(), "case-insensitive");

            System.setProperty("organellium.render.backend", "gl");
            assertFalse(DepthEdgeAA.backendVulkan());
        } finally {
            if (previous == null) {
                System.clearProperty("organellium.render.backend");
            } else {
                System.setProperty("organellium.render.backend", previous);
            }
        }
    }

    @Test
    void thresholdsDefaultWhenFlagsAbsent() {
        float[] t = DepthEdgeAA.resolveThresholds(null, null);
        assertEquals(DepthEdgeAA.DEFAULT_T0, t[0], 1.0e-6f);
        assertEquals(DepthEdgeAA.DEFAULT_T1, t[1], 1.0e-6f);
        assertTrue(t[0] < t[1], "la rampa t0..t1 debe ser creciente");
    }

    @Test
    void thresholdsAcceptOverrides() {
        float[] t = DepthEdgeAA.resolveThresholds("0.1", "0.9");
        assertEquals(0.1f, t[0], 1.0e-6f);
        assertEquals(0.9f, t[1], 1.0e-6f);
    }

    @Test
    void thresholdsHealGarbageAndInvalidOrder() {
        // parseo fallido de un solo lado => ese default, el otro se respeta
        float[] t = DepthEdgeAA.resolveThresholds("abc", "0.9");
        assertEquals(DepthEdgeAA.DEFAULT_T0, t[0], 1.0e-6f);
        assertEquals(0.9f, t[1], 1.0e-6f);

        // NaN / fuera de rango => default de ese lado
        t = DepthEdgeAA.resolveThresholds("NaN", "0.5");
        assertEquals(DepthEdgeAA.DEFAULT_T0, t[0], 1.0e-6f);
        assertEquals(0.5f, t[1], 1.0e-6f);

        // fuera de rango de un lado => default de ESE lado, el otro se respeta
        t = DepthEdgeAA.resolveThresholds("1.5", "0.5");
        assertEquals(DepthEdgeAA.DEFAULT_T0, t[0], 1.0e-6f);
        assertEquals(0.5f, t[1], 1.0e-6f);

        // rampa invertida o degenerada (t0 >= t1) => ambos defaults
        float[] inv = DepthEdgeAA.resolveThresholds("0.9", "0.1");
        assertEquals(DepthEdgeAA.DEFAULT_T0, inv[0], 1.0e-6f);
        assertEquals(DepthEdgeAA.DEFAULT_T1, inv[1], 1.0e-6f);

        float[] eq = DepthEdgeAA.resolveThresholds("0.5", "0.5");
        assertEquals(DepthEdgeAA.DEFAULT_T0, eq[0], 1.0e-6f);
        assertEquals(DepthEdgeAA.DEFAULT_T1, eq[1], 1.0e-6f);
    }

    @Test
    void smoothRampHasNoMask() {
        // Vision rasante: la depth por pixel satura en ~3e-5 (D32, mitad de la
        // pantalla) pero la SEGUNDA diferencia de una superficie lisa ~ 0 -> sin
        // mascara (este era el falso positivo del maxDeltaVecino puro del spec).
        float[] t = DepthEdgeAA.resolveThresholds(null, null);
        float ratio = DepthEdgeAA.edgeRatio(1.0e-9f, 3.0e-5f);
        float mask = DepthEdgeAA.mask(ratio, t[0], t[1]);
        assertEquals(0.0f, mask, 1.0e-6f, "rampa lisa no debe recibir AA: ratio=" + ratio);
    }

    @Test
    void blockStepGetsFullMask() {
        // Step de un bloque a ~50 bloques en depth D32 crudo: |lap| ~ |grad| =>
        // ratio ~ 1 => mascara completa (los beads del seam se suavizan).
        float[] t = DepthEdgeAA.resolveThresholds(null, null);
        float step = 1.96e-5f;
        float ratio = DepthEdgeAA.edgeRatio(step, step);
        float mask = DepthEdgeAA.mask(ratio, t[0], t[1]);
        assertTrue(ratio > t[1], "el ratio del step debe superar t1: " + ratio);
        assertTrue(mask > 0.9f, "mascara casi completa en el seam: " + mask);
    }

    @Test
    void depthNoiseStaysBelowTheMask() {
        // Ruido de precision del depth (~2 ULP de D32 en [0.5,1]) en una cara plana
        // (gradiente ~ 0) no debe levantar mascara: por eso existe el noise floor.
        float[] t = DepthEdgeAA.resolveThresholds(null, null);
        float ratio = DepthEdgeAA.edgeRatio(2.0e-7f, 0.0f);
        assertTrue(ratio < t[0], "el ruido queda bajo t0: ratio=" + ratio);
        assertEquals(0.0f, DepthEdgeAA.mask(ratio, t[0], t[1]), 1.0e-6f);
    }

    @Test
    void maskIsSmoothstepBetweenThresholds() {
        float t0 = 0.3f;
        float t1 = 0.8f;
        assertEquals(0.0f, DepthEdgeAA.mask(t0 - 0.1f, t0, t1), 1.0e-6f);
        assertEquals(0.0f, DepthEdgeAA.mask(t0, t0, t1), 1.0e-6f);
        assertEquals(0.5f, DepthEdgeAA.mask((t0 + t1) * 0.5f, t0, t1), 1.0e-4f);
        assertEquals(1.0f, DepthEdgeAA.mask(t1, t0, t1), 1.0e-6f);
        assertEquals(1.0f, DepthEdgeAA.mask(t1 + 1.0f, t0, t1), 1.0e-6f);

        // monotonica creciente
        float prev = -1.0f;
        for (float x = 0.0f; x <= 1.5f; x += 0.01f) {
            float m = DepthEdgeAA.mask(x, t0, t1);
            assertTrue(m >= prev, "mask no monotonica en " + x + ": " + m + " < " + prev);
            prev = m;
        }

        // rampa invalida => sin mascara (nunca smoothstep invertido)
        assertEquals(0.0f, DepthEdgeAA.mask(1.0f, 0.8f, 0.3f), 1.0e-6f);
    }

    @Test
    void skyGuardOnlyTriggersAtTheClearValue() {
        assertTrue(DepthEdgeAA.isSky(1.0f), "clear depth = 1.0f es cielo");
        assertTrue(DepthEdgeAA.isSky(DepthEdgeAA.SKY_DEPTH));
        // geometria al limite del render distance (512 bloques, near 0.05): ~0.99990
        assertFalse(DepthEdgeAA.isSky(0.9999023f), "terreno lejano no es cielo");
        assertFalse(DepthEdgeAA.isSky(0.5f));
        assertFalse(DepthEdgeAA.isSky(0.0f));
    }
}
