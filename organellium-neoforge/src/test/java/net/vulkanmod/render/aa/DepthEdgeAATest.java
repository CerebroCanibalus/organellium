// [DELTA] DepthEdgeAA v5: tests puros del flag/umbrales y del clasificador por
// delta de depth linealizada en UNIDADES DE BLOQUE (sin Vulkan, sin LWJGL:
// DepthEdgeAA no carga MappedBuffer, esa vive en DepthEdgeUniforms). Son los
// mismos numeros que espeja depth_edge_present.fsh.
package net.vulkanmod.render.aa;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DepthEdgeAATest {

    // Terminos {A,B} del escenario tipico: near 0.05, far 512 (vista 8 = chunks*64).
    private static final float NEAR = DepthEdgeAA.PROJECTION_NEAR;
    private static final float FAR = 512.0f;
    private static final float[] AB = DepthEdgeAA.projectionTerms(NEAR, FAR);

    /** Depth cruda del target offscreen para una distancia en bloques (espejo shader). */
    private static float dOf(float blocks) {
        return AB[0] + AB[1] / blocks;
    }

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
    void edgeBlocksDefaultWhenFlagsAbsent() {
        float[] t = DepthEdgeAA.resolveEdgeBlocks(null, null);
        assertEquals(0.5f, t[0], 1.0e-6f, "low default = 0.5 bloques (v6: atrapa escalones de 1 bloque)");
        assertEquals(1.5f, t[1], 1.0e-6f, "high default = 1.5 bloques (v6)");
        assertTrue(t[0] < t[1], "la rampa low..high debe ser creciente");
    }

    @Test
    void edgeBlocksAcceptOverrides() {
        float[] t = DepthEdgeAA.resolveEdgeBlocks("2.0", "4.0");
        assertEquals(2.0f, t[0], 1.0e-6f);
        assertEquals(4.0f, t[1], 1.0e-6f);
    }

    @Test
    void edgeBlocksHealGarbageAndInvalidOrder() {
        // parseo fallido de un solo lado => ese default, el otro se respeta
        float[] t = DepthEdgeAA.resolveEdgeBlocks("abc", "4.0");
        assertEquals(0.5f, t[0], 1.0e-6f);
        assertEquals(4.0f, t[1], 1.0e-6f);

        // NaN / no positivo => default de ese lado; si el rampa resultante queda
        // invalida (low default 0.5 >= high 0.5) => ambos defaults
        t = DepthEdgeAA.resolveEdgeBlocks("NaN", "0.5");
        assertEquals(0.5f, t[0], 1.0e-6f);
        assertEquals(1.5f, t[1], 1.0e-6f, "rampa invalida tras healing => high default");

        t = DepthEdgeAA.resolveEdgeBlocks("NaN", "5.0");
        assertEquals(0.5f, t[0], 1.0e-6f);
        assertEquals(5.0f, t[1], 1.0e-6f, "rampa valida tras healing => high respeta");

        t = DepthEdgeAA.resolveEdgeBlocks("-1.0", "2.0");
        assertEquals(0.5f, t[0], 1.0e-6f);
        assertEquals(2.0f, t[1], 1.0e-6f);

        // rampa invertida o degenerada (low >= high) => ambos defaults
        float[] inv = DepthEdgeAA.resolveEdgeBlocks("4.0", "1.5");
        assertEquals(0.5f, inv[0], 1.0e-6f);
        assertEquals(1.5f, inv[1], 1.0e-6f);

        float[] eq = DepthEdgeAA.resolveEdgeBlocks("2.0", "2.0");
        assertEquals(0.5f, eq[0], 1.0e-6f);
        assertEquals(1.5f, eq[1], 1.0e-6f);
    }

    @Test
    void projectionTermsMatchTheVerifiedDepthCurve() {
        // Linealizacion exacta en los extremos de la curva verificada en codigo
        // (rango [0.5,1.0]: near->0.5, far->1.0). Tolerancia logica: 1.0 - A son
        // ~5e-5 y un ULP de float ahi ya mueve la distancia ~0.1%.
        assertEquals(NEAR, DepthEdgeAA.depthToBlocks(0.5f, AB[0], AB[1]), 1.0e-4f);
        assertEquals(FAR, DepthEdgeAA.depthToBlocks(1.0f, AB[0], AB[1]), 1.0f);

        // Interpolacion: 256 bloques -> d ~ 0.99995 (el numero del comentario v4).
        float d256 = dOf(256.0f);
        assertTrue(d256 > 0.9999f && d256 < 1.0f, "d(256) fuera de rango: " + d256);
        assertEquals(256.0f, DepthEdgeAA.depthToBlocks(d256, AB[0], AB[1]), 0.5f);
    }

    @Test
    void farDistanceIsChunksTimesSixtyFour() {
        // GameRenderer 1.21.1: far = effectiveRenderDistance*16*4 (vista 8 -> 512).
        assertEquals(512.0f, DepthEdgeAA.farDistance(8), 1.0e-6f);
        assertEquals(2048.0f, DepthEdgeAA.farDistance(32), 1.0e-6f);
        // clamps sanos si la options no esta disponible
        assertEquals(128.0f, DepthEdgeAA.farDistance(0), 1.0e-6f);
    }

    @Test
    void flatPlaneHasNoMaskAtAnyAngle() {
        // Vision rasante: un plano visto de canto tiene depth que cambia MUCHO por
        // pixel (10 -> 11.1 -> 9.1) pero 1/dist sigue siendo afine => 2da
        // diferencia ~0 => delta 0 => sin AA en el suelo (el falso positivo del
        // maxDeltaVecino del spec).
        float z0 = 10.0f, zL = 1.0f / 0.09f, zR = 1.0f / 0.11f;
        float zU = 1.0f / 0.095f, zD = 1.0f / 0.105f;

        float delta = DepthEdgeAA.edgeDeltaBlocks(dOf(z0), dOf(zL), dOf(zR), dOf(zU), dOf(zD), AB[0], AB[1]);
        assertEquals(0.0f, delta, 1.0e-3f, "plano rasante no debe levantar delta: " + delta);
        assertEquals(0.0f, DepthEdgeAA.classifyMask(dOf(z0), dOf(zL), dOf(zR), dOf(zU), dOf(zD),
                AB[0], AB[1], 1.5f, 3.0f), 1.0e-6f);
    }

    @Test
    void oneBlockStepGetsPartialMask() {
        // [DELTA v6] ANTES este test exigia que un escalon de 1 bloque quedara NITIDO
        // (mask 0 con low=1.5). La observacion en cliente fue "los mismos dientes de
        // sierra en todos los niveles": los dientes de sierra de un mundo voxel SON
        // los escalones de 1 bloque, asi que el criterio se INVIERTE: delta ~= 1.0
        // bloque cae en el medio de la rampa nueva (0.5..1.5) => mask parcial.
        float delta = DepthEdgeAA.edgeDeltaBlocks(dOf(100.0f), dOf(100.0f), dOf(101.0f),
                dOf(100.0f), dOf(100.0f), AB[0], AB[1]);
        assertTrue(delta > 0.85f && delta < 1.05f, "paso de 1 bloque debe medir ~1: " + delta);

        float m = DepthEdgeAA.edgeMask(delta, DepthEdgeAA.DEFAULT_EDGE_BLOCKS_LOW,
                DepthEdgeAA.DEFAULT_EDGE_BLOCKS_HIGH);
        assertTrue(m > 0.3f && m < 0.6f, "escalon de 1 bloque => mask parcial con el default v6: " + m);

        // >= 2 bloques ya satura la rampa nueva (mask 1)
        float d2 = DepthEdgeAA.edgeDeltaBlocks(dOf(100.0f), dOf(100.0f), dOf(102.0f),
                dOf(100.0f), dOf(100.0f), AB[0], AB[1]);
        assertEquals(1.0f, DepthEdgeAA.edgeMask(d2, DepthEdgeAA.DEFAULT_EDGE_BLOCKS_LOW,
                DepthEdgeAA.DEFAULT_EDGE_BLOCKS_HIGH), 1.0e-6f);

        // lo mismo cerca (sesgo cero por el factor z0*zVecino)
        float cerca = DepthEdgeAA.edgeDeltaBlocks(dOf(8.0f), dOf(8.0f), dOf(9.0f),
                dOf(8.0f), dOf(8.0f), AB[0], AB[1]);
        assertEquals(1.0f, cerca, 0.05f, "paso de 1 bloque a 8 bloques: " + cerca);
    }

    @Test
    void groupStepGetsBlended() {
        // Step de GRUPO (4 bloques, p.ej. borde de plataforma contra vacio):
        // delta ~= 4.0 (menos el piso ~0.05) => mascara completa.
        float delta = DepthEdgeAA.edgeDeltaBlocks(dOf(100.0f), dOf(100.0f), dOf(104.0f),
                dOf(100.0f), dOf(100.0f), AB[0], AB[1]);
        assertTrue(delta > 3.5f, "paso de 4 bloques debe medir ~4: " + delta);
        assertEquals(1.0f, DepthEdgeAA.edgeMask(delta, 1.5f, 3.0f), 1.0e-6f);

        // paso de 2 bloques => transicion suave (0 < mask < 1)
        float d2 = DepthEdgeAA.edgeDeltaBlocks(dOf(100.0f), dOf(100.0f), dOf(102.0f),
                dOf(100.0f), dOf(100.0f), AB[0], AB[1]);
        assertTrue(d2 > 1.85f && d2 < 2.05f, "paso de 2 bloques debe medir ~2: " + d2);
        float m2 = DepthEdgeAA.edgeMask(d2, 1.5f, 3.0f);
        assertTrue(m2 > 0.0f && m2 < 1.0f, "paso de 2 bloques en la rampa: " + m2);
    }

    @Test
    void skySilhouetteFromTerrainSideBlends() {
        // Centro TERRENO con vecino CIelo (delta enorme) => SI se mezcla (guard
        // invertido del v4: la silueta se suaviza contra el cielo).
        float delta = DepthEdgeAA.edgeDeltaBlocks(dOf(100.0f), dOf(100.0f), DepthEdgeAA.SKY_DEPTH,
                dOf(100.0f), dOf(100.0f), AB[0], AB[1]);
        assertTrue(delta > 3.0f, "silueta debe saturar la rampa: " + delta);
        assertEquals(1.0f, DepthEdgeAA.classifyMask(dOf(100.0f), dOf(100.0f), DepthEdgeAA.SKY_DEPTH,
                dOf(100.0f), dOf(100.0f), AB[0], AB[1], 1.5f, 3.0f), 1.0e-6f);
    }

    @Test
    void skyCenterHasNoMask() {
        // El cielo NUNCA se toca: centro sky => 0 aunque sus vecinos sean terreno.
        float delta = DepthEdgeAA.edgeDeltaBlocks(DepthEdgeAA.SKY_DEPTH, dOf(50.0f), dOf(50.0f),
                dOf(50.0f), dOf(50.0f), AB[0], AB[1]);
        assertEquals(0.0f, delta, 1.0e-6f);
        assertEquals(0.0f, DepthEdgeAA.classifyMask(DepthEdgeAA.SKY_DEPTH, dOf(50.0f), dOf(50.0f),
                dOf(50.0f), dOf(50.0f), AB[0], AB[1], 1.5f, 3.0f), 1.0e-6f);
    }

    @Test
    void depthNoiseStaysBelowTheMask() {
        // Ruido de cuantizacion D32 (~1 ULP en [0.5,1] ~= 6e-8) en una cara plana
        // no debe levantar mascara a ninguna distancia: por eso existe CURV_NOISE.
        // Peor caso: los DOS vecinos desplazados en el mismo sentido.
        float ulp = 6.0e-8f;
        float delta = DepthEdgeAA.edgeDeltaBlocks(dOf(100.0f), dOf(100.0f) + ulp, dOf(100.0f) + ulp,
                dOf(100.0f) + ulp, dOf(100.0f) + ulp, AB[0], AB[1]);
        assertEquals(0.0f, delta, 1.0e-6f, "ruido D32 no debe levantar delta: " + delta);

        // y a distancia larga (z=400, donde el error de distancia por ULP crece ~z^2)
        float deltaLargo = DepthEdgeAA.edgeDeltaBlocks(dOf(400.0f), dOf(400.0f) + ulp, dOf(400.0f) + ulp,
                dOf(400.0f) + ulp, dOf(400.0f) + ulp, AB[0], AB[1]);
        assertEquals(0.0f, deltaLargo, 1.0e-6f, "ruido D32 lejano no debe levantar delta: " + deltaLargo);
    }

    @Test
    void edgeMaskIsSmoothstepBetweenThresholds() {
        float low = 1.5f;
        float high = 3.0f;
        assertEquals(0.0f, DepthEdgeAA.edgeMask(low - 0.1f, low, high), 1.0e-6f);
        assertEquals(0.0f, DepthEdgeAA.edgeMask(low, low, high), 1.0e-6f);
        assertEquals(0.5f, DepthEdgeAA.edgeMask((low + high) * 0.5f, low, high), 1.0e-4f);
        assertEquals(1.0f, DepthEdgeAA.edgeMask(high, low, high), 1.0e-6f);
        assertEquals(1.0f, DepthEdgeAA.edgeMask(high + 5.0f, low, high), 1.0e-6f);

        // monotonica creciente
        float prev = -1.0f;
        for (float x = 0.0f; x <= 8.0f; x += 0.02f) {
            float m = DepthEdgeAA.edgeMask(x, low, high);
            assertTrue(m >= prev, "mask no monotonica en " + x + ": " + m + " < " + prev);
            prev = m;
        }

        // rampa invalida => sin mascara (nunca smoothstep invertido)
        assertEquals(0.0f, DepthEdgeAA.edgeMask(2.0f, high, low), 1.0e-6f);
    }

    @Test
    void debugModeParses() {
        assertEquals(DepthEdgeAA.DEBUG_OFF, DepthEdgeAA.parseDebugMode(null));
        assertEquals(DepthEdgeAA.DEBUG_OFF, DepthEdgeAA.parseDebugMode("off"));
        assertEquals(DepthEdgeAA.DEBUG_MASK, DepthEdgeAA.parseDebugMode("mask"));
        assertEquals(DepthEdgeAA.DEBUG_MASK, DepthEdgeAA.parseDebugMode(" MASK "), "case-insensitive + trim");
        assertEquals(DepthEdgeAA.DEBUG_DELTA, DepthEdgeAA.parseDebugMode("delta"));
        assertEquals(DepthEdgeAA.DEBUG_DELTA, DepthEdgeAA.parseDebugMode("Delta"));
        assertEquals(DepthEdgeAA.DEBUG_OFF, DepthEdgeAA.parseDebugMode("bogus"), "default off");
        assertEquals(DepthEdgeAA.DEBUG_OFF, DepthEdgeAA.parseDebugMode(""));
    }

    @Test
    void skyGuardOnlyTriggersAtTheClearValue() {
        assertTrue(DepthEdgeAA.isSky(1.0f), "clear depth = 1.0f es cielo");
        assertTrue(DepthEdgeAA.isSky(DepthEdgeAA.SKY_DEPTH));
        // geometria a media distancia (256 bloques, far 512): ~0.99995
        assertFalse(DepthEdgeAA.isSky(0.9999f), "terreno lejano no es cielo");
        assertFalse(DepthEdgeAA.isSky(0.5f));
        assertFalse(DepthEdgeAA.isSky(0.0f));
    }

    @Test
    void worldDepthSnapshotOnlyOnThePostWorldDepthOnlyClear() {
        // [DELTA v7] Solo la PRIMERA depth-only clear del frame (la pre-mano, justo
        // tras renderLevel) contiene el TERRENO: los clears pre/post-GUI ya lo
        // perdieron. Copiar en todos = quedarse con el ultimo => el present leia todo
        // cielo => cero AA en cualquier nivel (bug visto en cliente: todo azul).
        assertTrue(DepthEdgeAA.shouldSnapshotWorldDepth(true, false, false, true),
                "flag ON + sin post-shader + depth-only + primera del frame = copiar");
        assertFalse(DepthEdgeAA.shouldSnapshotWorldDepth(true, false, false, false),
                "ya se copio en este frame (clear pre/post-GUI) => NO re-copiar");
        assertFalse(DepthEdgeAA.shouldSnapshotWorldDepth(false, false, false, true),
                "flag OFF => jamas (camino scaled/FSR de Volcanic byte-identico)");
        assertFalse(DepthEdgeAA.shouldSnapshotWorldDepth(true, true, false, true),
                "post-shader activo => su propio present/capturedWorldDepth manda");
        assertFalse(DepthEdgeAA.shouldSnapshotWorldDepth(true, false, true, true),
                "clear de inicio de mundo (color+depth) NO se copia");
        assertFalse(DepthEdgeAA.shouldSnapshotWorldDepth(false, true, true, false));
    }
}
