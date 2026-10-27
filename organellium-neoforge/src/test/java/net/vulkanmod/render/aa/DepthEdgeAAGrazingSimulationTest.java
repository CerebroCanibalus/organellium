// [DELTA] Organellium (2026-10-14): simulacion OFFLINE del grid de depth que produce el
// cliente, para medir el clasificador sin Vulkan. Valida el FIX #A (metrica de ALTURA).
//
// Bug #A (medido en cliente por el General): el clasificador media en LONGITUD DE RAYO y
// un escalon vertical de dh mide dh/sin(theta) ahi => ~2 cerca (theta=30) y >=8 lejos
// (theta=7) => pasaba el umbral 2.0 SOLO a distancia => REJILLA en vistas rasantes.
// Con mx = z * EYE_REFERENCE (fix) la medida es ALTURA VERTICAL: ~dh a cualquier distancia.
//
// Modelo: camara a altura de ojo (1.62) sobre terreno horizontal; el rayo con elevacion
// theta golpea a t = 1.62/sin(theta); un escalon de dh mueve t en dh/sin(theta). Se
// cuantiza a D24 (formato real) y se usa la proyeccion real (near 0.05, far chunks*64).
package net.vulkanmod.render.aa;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DepthEdgeAAGrazingSimulationTest {

    private static final float NEAR = 0.05f;
    private static final float FAR = 32.0f * 64.0f;   // chunks=32 => 2048 (cliente real)
    private static final float CAM_HEIGHT = 1.62f;    // ojo del jugador sobre el suelo
    private static final int D24 = 1 << 24;
    private static final float THRESHOLD = 2.0f;      // edgeBlocksLow del cliente

    /** Cuantiza un depth a D24 UNORM (lo que VulkanImage usa en el cliente). */
    private static float quantize24(float d) {
        return (float) Math.round((double) d * D24) / (float) D24;
    }

    /** Longitud de rayo para un rayo con elevacion theta que golpea terreno a altura h. */
    private static float viewLength(float thetaRad, float terrainHeight) {
        float s = (float) Math.sin(thetaRad);
        return (CAM_HEIGHT - terrainHeight) / s;
    }

    /**
     * Convierte la longitud de rayo (bloques) al VALOR DEL BUFFER de profundidad con la
     * proyeccion real: d = A + B/z. (Sin esto edgeDeltaBlocks() ve d>1, calcula z<0 y
     * devuelve 0 por su guard - error del primer intento de esta simulacion.)
     */
    private static float depthOf(float rayLengthBlocks) {
        float[] ab = DepthEdgeAA.projectionTerms(NEAR, FAR);
        return ab[0] + ab[1] / rayLengthBlocks;
    }

    /**
     * Mide el clasificador REAL (espejo del shader) con una escalera de profundidad:
     * centro + izquierda en el terreno base, derecha en el terreno escalonado dh bloques
     * (un muro vertical: mismo rayo, altura distinta => misma elevacion theta).
     * sinTheta = componente vertical del rayo (coherente con la geometria del modelo).
     */
    private static float measureStep(float thetaRad, float stepBlocks) {
        float[] ab = DepthEdgeAA.projectionTerms(NEAR, FAR);
        float base = depthOf(viewLength(thetaRad, 0.0f));
        float stepped = depthOf(viewLength(thetaRad, -stepBlocks));
        float sinTheta = (float) Math.sin(thetaRad);
        return DepthEdgeAA.edgeDeltaBlocks(
                quantize24(base), quantize24(base), quantize24(stepped),
                quantize24(base), quantize24(base), ab[0], ab[1], sinTheta);
    }

    /** Superficie plana (costura coplanar): la medida debe ser ~0 siempre. */
    private static float measurePlane(float thetaRad) {
        return measureStep(thetaRad, 0.0f);
    }

    /** Elevaciones usadas: cerca (mirando abajo), media y vista rasante (lejos). */
    private static float[] angles() {
        return new float[]{(float) Math.toRadians(30.0), (float) Math.toRadians(15.0),
                (float) Math.toRadians(7.0)};
    }

    /**
     * FIX #A: un escalon VERTICAL de 1 bloque mide ~1 (no 2 ni 8) A CUALQUIER distancia
     * y queda POR DEBAJO del umbral => nitido (regla de oro: no se aliasean bloques
     * individuales). Este era el bug: la metrica vieja daba 2 cerca y >=8 lejos.
     */
    @Test
    void oneBlockVerticalStepMeasuresOneBlockAndStaysSharp() {
        for (float theta : angles()) {
            float measured = measureStep(theta, 1.0f);
            String ctx = ", theta=" + Math.toDegrees(theta) + " grados";
            // Contrato "paso - piso": mide dh menos CURV_NOISE (0.3) => 1 - 0.3 = 0.7.
            assertEquals(1.0f - DepthEdgeAA.CURV_NOISE, measured, 0.06f,
                    "1 bloque de altura ~1 menos el piso (medido " + measured + ctx + ")");
            assertTrue(measured < THRESHOLD,
                    "1 bloque DEBE quedar bajo el umbral => NITIDO (medido " + measured + ctx + ")");
        }
    }

    /**
     * La metrica sigue siendo util: un CUMULO de 3 bloques pasa el umbral a cualquier
     * distancia => el gate lo aprueba y recibe AA.
     */
    @Test
    void threeBlockClusterPassesThresholdAtAnyDistance() {
        for (float theta : angles()) {
            float measured = measureStep(theta, 3.0f);
            String ctx = ", theta=" + Math.toDegrees(theta) + " grados";
            assertEquals(3.0f - DepthEdgeAA.CURV_NOISE, measured, 0.06f,
                    "3 bloques de altura ~3 menos el piso (medido " + measured + ctx + ")");
            assertTrue(measured >= THRESHOLD,
                    "cumulo de 3 DEBE pasar el umbral (medido " + measured + ctx + ")");
        }
    }

    /**
     * La superficie plana (costuras coplanares: el grid por bloque) mide ~0 a cualquier
     * angulo, incluida la vista rasante. Si esto falla, vuelve la rejilla.
     */
    @Test
    void flatPlaneMeasuresZeroAtAnyDistance() {
        for (float theta : angles()) {
            float measured = measurePlane(theta);
            assertTrue(measured < 0.05f,
                    "plano coplanar debe medir ~0 (medido " + measured + ", theta="
                            + Math.toDegrees(theta) + " grados)");
        }
    }
}
