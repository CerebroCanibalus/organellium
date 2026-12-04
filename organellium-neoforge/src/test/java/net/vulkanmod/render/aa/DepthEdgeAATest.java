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
    void backendGateDefaultsToVulkan() {
        // [DELTA] 2026-12-03: el DEFAULT del backend es VULKAN (decision de producto 2026-11-15).
        // Antes cada lector escribia su propio default y dos de ellos decian "vulkan" mientras seis
        // decian "gl": en produccion el cliente corria el camino GL con el feed de luz de Vulkan
        // encendido y moria con `Renderer.INSTANCE is null`. Ahora todos leen Backend.esVulkan().
        String previous = System.getProperty("organellium.render.backend");
        try {
            System.clearProperty("organellium.render.backend");
            assertTrue(DepthEdgeAA.backendVulkan(), "default del flag backend = vulkan");

            System.setProperty("organellium.render.backend", "vulkan");
            assertTrue(DepthEdgeAA.backendVulkan());

            System.setProperty("organellium.render.backend", "VULKAN");
            assertTrue(DepthEdgeAA.backendVulkan(), "case-insensitive");

            System.setProperty("organellium.render.backend", "gl");
            assertFalse(DepthEdgeAA.backendVulkan(), "el camino legacy se apaga con =gl");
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
        assertEquals(2.0f, t[0], 1.0e-6f, "low default = 2.0 (v15: cumulo de 2 bloques; 1.0 = arena)");
        assertEquals(3.0f, t[1], 1.0e-6f, "high default = 3.0 bloques");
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
        assertEquals(2.0f, t[0], 1.0e-6f);
        assertEquals(4.0f, t[1], 1.0e-6f);

        // NaN / no positivo => default de ese lado; si la rampa resultante queda invertida
        // (low default 2.0 >= high 0.5) => high se DERIVA (low * RAMP_FACTOR).
        t = DepthEdgeAA.resolveEdgeBlocks("NaN", "0.5");
        assertEquals(2.0f, t[0], 1.0e-6f);
        assertEquals(6.0f, t[1], 1.0e-6f, "rampa invertida tras healing => high derivado");

        t = DepthEdgeAA.resolveEdgeBlocks("NaN", "5.0");
        assertEquals(2.0f, t[0], 1.0e-6f);
        assertEquals(5.0f, t[1], 1.0e-6f, "rampa valida tras healing => high respeta");

        t = DepthEdgeAA.resolveEdgeBlocks("-1.0", "2.0");
        assertEquals(2.0f, t[0], 1.0e-6f);
        assertEquals(6.0f, t[1], 1.0e-6f, "low default 2.0 == high 2.0 => high derivado");

        // [DELTA v14] Rampa invertida o degenerada: low MANDA (antes se reseteaba en silencio
        // y la calibracion por flag media el default) y high se DERIVA de low.
        float[] inv = DepthEdgeAA.resolveEdgeBlocks("4.0", "1.5");
        assertEquals(4.0f, inv[0], 1.0e-6f, "low del usuario sobrevive a la rampa invertida");
        assertEquals(12.0f, inv[1], 1.0e-6f, "high derivado = low * RAMP_FACTOR");

        float[] eq = DepthEdgeAA.resolveEdgeBlocks("2.0", "2.0");
        assertEquals(2.0f, eq[0], 1.0e-6f);
        assertEquals(6.0f, eq[1], 1.0e-6f);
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

    /** Elevacion del rayo fisicamente coherente con una distancia t (camara 1.62 sobre el suelo). */
    private static float sinAt(float t) {
        return 1.62f / t;
    }

    /**
     * Mide un ESCALON VERTICAL de dh bloques a distancia t: la geometria real mete
     * dh/sin(theta) de longitud de rayo (FIX #A: el clasificador mide ALTURA = dt*sin).
     */
    private static float deltaOfStep(float t, float dh) {
        float s = sinAt(t);
        return DepthEdgeAA.edgeDeltaBlocks(dOf(t), dOf(t), dOf(t + dh / s),
                dOf(t), dOf(t), AB[0], AB[1], s);
    }

    @Test
    void flatPlaneHasNoMaskAtAnyAngle() {
        // Vision rasante: un plano HORIZONTAL visto de canto tiene depth que cambia MUCHO
        // por pixel (10 -> 11.1 -> 9.1) pero la ALTURA no cambia => sin AA en el suelo.
        float z0 = 10.0f, zL = 1.0f / 0.09f, zR = 1.0f / 0.11f;
        float zU = 1.0f / 0.095f, zD = 1.0f / 0.105f;
        float sinTheta = sinAt(z0);   // coherente con t=10 (1.62/10)

        float delta = DepthEdgeAA.edgeDeltaBlocks(dOf(z0), dOf(zL), dOf(zR), dOf(zU), dOf(zD),
                AB[0], AB[1], sinTheta);
        assertEquals(0.0f, delta, 1.0e-3f, "plano horizontal no debe levantar delta: " + delta);
        assertEquals(0.0f, DepthEdgeAA.classifyMask(dOf(z0), dOf(zL), dOf(zR), dOf(zU), dOf(zD),
                AB[0], AB[1], sinTheta, 1.5f, 3.0f), 1.0e-6f);
    }

    @Test
    void oneBlockStepStaysSharpUnderV14Policy() {
        // [DELTA v14] INVERSION de politica: "NO se aliasean BLOQUES INDIVIDUALES" (la
        // arena voxel esta LLENA de escalones de 1 bloque => AA'earlos = la rejilla).
        // [DELTA 2026-10-14, FIX #A] el clasificador mide ALTURA vertical (dh = dt*sin),
        // invariante a la distancia: 1 bloque mide ~1 en LEJANO y en CERCA => nitido;
        // un CUMULO (>= 2 bloques) pasa el umbral 2.0 => mask completa.
        float lejano = deltaOfStep(100.0f, 1.0f);
        float bias = DepthEdgeAA.CURV_NOISE;
        assertTrue(Math.abs(lejano - (1.0f - bias)) < 0.06f,
                "1 bloque en lejano mide 1 menos el piso: " + lejano);
        float mLejano = DepthEdgeAA.edgeMask(lejano, DepthEdgeAA.DEFAULT_EDGE_BLOCKS_LOW,
                DepthEdgeAA.DEFAULT_EDGE_BLOCKS_HIGH);
        assertTrue(mLejano < 0.15f, "escalon de 1 bloque en lejano => NITIDO: " + mLejano);

        float cerca = deltaOfStep(8.0f, 1.0f);
        assertTrue(Math.abs(cerca - (1.0f - bias)) < 0.06f,
                "1 bloque en cerca mide 1 menos el piso (invariante): " + cerca);
        float mCerca = DepthEdgeAA.edgeMask(cerca, DepthEdgeAA.DEFAULT_EDGE_BLOCKS_LOW,
                DepthEdgeAA.DEFAULT_EDGE_BLOCKS_HIGH);
        assertTrue(mCerca < 0.15f, "escalon de 1 bloque en cerca => NITIDO: " + mCerca);

        // >= 2 bloques = CUMULO => satura la rampa del default (mask 1)
        float d2 = deltaOfStep(100.0f, 4.0f);
        assertEquals(1.0f, DepthEdgeAA.edgeMask(d2, DepthEdgeAA.DEFAULT_EDGE_BLOCKS_LOW,
                DepthEdgeAA.DEFAULT_EDGE_BLOCKS_HIGH), 1.0e-6f, "cumulo de 4 bloques => mask 1");
    }

    @Test
    void groupStepGetsBlended() {
        // Step de GRUPO (4 bloques, p.ej. borde de plataforma contra vacio):
        // delta ~= 4.0 (menos el piso) => mascara completa. [FIX #A: en ALTURA, invariante.]
        float delta = deltaOfStep(100.0f, 4.0f);
        assertTrue(delta > 3.5f, "paso de 4 bloques debe medir ~4: " + delta);
        assertEquals(1.0f, DepthEdgeAA.edgeMask(delta, 1.5f, 3.0f), 1.0e-6f);

        // paso de 2 bloques => transicion suave (0 < mask < 1)
        float d2 = deltaOfStep(100.0f, 2.0f);
        assertTrue(Math.abs(d2 - (2.0f - DepthEdgeAA.CURV_NOISE)) < 0.06f,
                "paso de 2 bloques mide 2 menos el piso: " + d2);
        float m2 = DepthEdgeAA.edgeMask(d2, 1.5f, 3.0f);
        assertTrue(m2 > 0.0f && m2 < 1.0f, "paso de 2 bloques en la rampa: " + m2);
    }

    @Test
    void skySilhouetteFromTerrainSideBlends() {
        // Centro TERRENO con vecino CIelo => silueta: el espejo (classifyMask) devuelve la
        // mascara completa igual que el shader (realEdge = silueta || delta >= low). El
        // delta POR SI SOLO es 0 aqui: el vecino cielo se EXCLUYE del escalon (su
        // "distancia" es el far plane = un falso escalon gigante).
        float sinTheta = sinAt(100.0f);
        float delta = DepthEdgeAA.edgeDeltaBlocks(dOf(100.0f), dOf(100.0f), DepthEdgeAA.SKY_DEPTH,
                dOf(100.0f), dOf(100.0f), AB[0], AB[1], sinTheta);
        assertEquals(0.0f, delta, 1.0e-3f,
                "vecino cielo NO debe aportar escalon (delta " + delta + ")");
        assertEquals(1.0f, DepthEdgeAA.classifyMask(dOf(100.0f), dOf(100.0f), DepthEdgeAA.SKY_DEPTH,
                dOf(100.0f), dOf(100.0f), AB[0], AB[1], sinTheta, 1.5f, 3.0f), 1.0e-6f,
                "pero la SILUETA si dispara => mask completa");
    }

    @Test
    void skyCenterHasNoMask() {
        // El cielo NUNCA se toca: centro sky => 0 aunque sus vecinos sean terreno.
        float sinTheta = sinAt(50.0f);
        float delta = DepthEdgeAA.edgeDeltaBlocks(DepthEdgeAA.SKY_DEPTH, dOf(50.0f), dOf(50.0f),
                dOf(50.0f), dOf(50.0f), AB[0], AB[1], sinTheta);
        assertEquals(0.0f, delta, 1.0e-6f);
        assertEquals(0.0f, DepthEdgeAA.classifyMask(DepthEdgeAA.SKY_DEPTH, dOf(50.0f), dOf(50.0f),
                dOf(50.0f), dOf(50.0f), AB[0], AB[1], sinTheta, 1.5f, 3.0f), 1.0e-6f);
    }

    @Test
    void depthNoiseStaysBelowTheMask() {
        // Ruido de cuantizacion D24 (~1 ULP ~= 6e-8) en una cara plana no debe levantar
        // mascara a ninguna distancia: por eso existe CURV_NOISE (piso 0.3 en el dominio
        // de ALTURA, donde el ruido es ULP*t*sin/|B| ~= 0.0015 a t=400).
        float ulp = 6.0e-8f;
        float s100 = sinAt(100.0f);
        float delta = DepthEdgeAA.edgeDeltaBlocks(dOf(100.0f), dOf(100.0f) + ulp, dOf(100.0f) + ulp,
                dOf(100.0f) + ulp, dOf(100.0f) + ulp, AB[0], AB[1], s100);
        assertEquals(0.0f, delta, 1.0e-6f, "ruido D24 no debe levantar delta: " + delta);

        // y a distancia larga (t=400)
        float s400 = sinAt(400.0f);
        float deltaLargo = DepthEdgeAA.edgeDeltaBlocks(dOf(400.0f), dOf(400.0f) + ulp, dOf(400.0f) + ulp,
                dOf(400.0f) + ulp, dOf(400.0f) + ulp, AB[0], AB[1], s400);
        assertEquals(0.0f, deltaLargo, 1.0e-6f, "ruido D24 lejano no debe levantar delta: " + deltaLargo);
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
