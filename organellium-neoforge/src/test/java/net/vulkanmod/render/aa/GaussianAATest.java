// [DELTA] U1 (2026-10-12): tests del Gaussian AA (tecnica de Bob Burrough, modo
// Equirectangular:4 posiciones fijas +/-0.25px elegidas por frame).
package net.vulkanmod.render.aa;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GaussianAATest {

    private static final float QUARTER = 0.25f;
    private static final float EPS = 1.0E-6f;

    @Test
    void cornersAreTheAuthorsQuarterPixelSquare() {
        // Las4 esquinas del cuadrado del autor: (±0.25, ±0.25), eje Y invertido
        // respecto de X en el par (-x,-y) -> se fija el paraje exacto de CameraJitter
        // (indices 0..3: (-,-), (+,-), (+,+), (-,+)) para que el caller no pueda
        // emparejar mal los ejes.
        assertEquals(-QUARTER, GaussianAA.offsetX(0), EPS);
        assertEquals(-QUARTER, GaussianAA.offsetY(0), EPS);
        assertEquals(QUARTER, GaussianAA.offsetX(1), EPS);
        assertEquals(-QUARTER, GaussianAA.offsetY(1), EPS);
        assertEquals(QUARTER, GaussianAA.offsetX(2), EPS);
        assertEquals(QUARTER, GaussianAA.offsetY(2), EPS);
        assertEquals(-QUARTER, GaussianAA.offsetX(3), EPS);
        assertEquals(QUARTER, GaussianAA.offsetY(3), EPS);
        // Ningun offset supera medio pixel (amplitud MINIMA = mitigacion del jitter
        // del autor; la version v1 usaba +/-0.5 continuo y era "demasiado jittery").
        for (int c = 0; c < 4; c++) {
            assertTrue(Math.abs(GaussianAA.offsetX(c)) <= QUARTER + EPS, "x > 0.25px");
            assertTrue(Math.abs(GaussianAA.offsetY(c)) <= QUARTER + EPS, "y > 0.25px");
        }
    }

    @Test
    void cornersCycleOverFrames() {
        // Sin variacion no hay muestreo estocastico = sin AA (trampa silenciosa).
        boolean sawA = false;
        boolean sawB = false;
        for (int i = 0; i < 200; i++) {
            int c = GaussianAA.nextCornerIndex();
            assertTrue(c >= 0 && c < 4, "indice fuera de rango: " + c);
            if (c == 0) {
                sawA = true;
            }
            if (c == 2) {
                sawB = true;
            }
        }
        assertTrue(sawA && sawB, "el patron no recorre las esquinas opuestas en 200 frames");
        // Pareado correcto de ejes: la esquina1 = (+0.25, -0.25) (X e Y con signos
        // opuestos) - un caller que eligiera X e Y por separado violaria el patron.
        assertNotEquals(GaussianAA.offsetX(1), GaussianAA.offsetY(1), "ejes mal pareados");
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
