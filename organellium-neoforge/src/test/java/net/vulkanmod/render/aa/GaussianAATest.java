// [DELTA] U1 (2026-10-12): tests del Gaussian AA (tecnica de Bob Burrough).
package net.vulkanmod.render.aa;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GaussianAATest {

    @Test
    void jitterStaysWithinHalfPixel() {
        // El jitter es sub-pixel: rango [-0.5, 0.5) en ambos ejes (10k muestras).
        for (int i = 0; i < 10_000; i++) {
            float x = GaussianAA.nextJitterX();
            float y = GaussianAA.nextJitterY();
            assertTrue(x >= -0.5f && x < 0.5f, "x fuera de rango: " + x);
            assertTrue(y >= -0.5f && y < 0.5f, "y fuera de rango: " + y);
        }
    }

    @Test
    void jitterActuallyVaries() {
        // Sin variacion no hay muestreo estocastico = sin AA (trampa silenciosa:
        // un jitter constante solo desplazaria la imagen, no la suavizaria).
        float first = GaussianAA.nextJitterX();
        boolean varied = false;
        for (int i = 0; i < 100 && !varied; i++) {
            varied = GaussianAA.nextJitterX() != first;
        }
        assertTrue(varied, "el jitter no varia entre frames");
        assertNotEquals(GaussianAA.nextJitterX(), GaussianAA.nextJitterY(), "ejes independientes");
    }

    @Test
    void flagIsOffByDefaultInTestJvm() {
        // Kill-switch: la JVM de tests NO debe recibir el flag (si llega como true,
        // hay contaminacion entre corridas - mismo contrato que SunDirectionalTest).
        String v = System.getProperty("organellium.render.gaussianAA");
        assertTrue(v == null || !"true".equalsIgnoreCase(v),
                "el flag llego como true a la JVM de tests: " + v);
    }
}
