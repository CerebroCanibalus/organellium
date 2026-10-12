// [DELTA] U1 R4: tests del patron MSAA del Gaussian AA (grid 1x1 con count=spp,
// patron rotated-grid fijo + jitter temporal global acotado, resuelto por frame).
// Corren SIN dispositivo Vulkan: supported=false => msaaSamples()=1, por eso el
// calculo de posiciones esta DESACOPLO de supported (baseX/baseY/sampleX/sampleY
// puros) y el clamp del flag se testea via parseSampleCount().
package net.vulkanmod.render.aa;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GaussianAASampleLocationsTest {

    @Test
    void msaaSamplesIsNeverNonPositiveAndDefaultsToOneWithoutDevice() {
        // Sin probe Vulkan (JVM de tests) el gate da 1 = camino vanilla; jamas <= 0.
        int n = GaussianAASampleLocations.msaaSamples();
        assertTrue(n >= 1, "msaaSamples() no puede ser <= 0: " + n);
        assertEquals(1, n, "sin device Vulkan soportado debe ser 1 (vanilla)");
    }

    @Test
    void sampleCountFlagClampsToTwoOrFour() {
        // El flag aaSamples solo acepta 2|4; cualquier otro (o parseo fallido) => 4.
        String previous = System.getProperty("organellium.render.aaSamples");
        try {
            System.clearProperty("organellium.render.aaSamples");
            assertEquals(4, GaussianAASampleLocations.parseSampleCount(), "default 4");

            System.setProperty("organellium.render.aaSamples", "2");
            assertEquals(2, GaussianAASampleLocations.parseSampleCount(), "2 es valido");

            System.setProperty("organellium.render.aaSamples", "4");
            assertEquals(4, GaussianAASampleLocations.parseSampleCount(), "4 es valido");

            System.setProperty("organellium.render.aaSamples", "8");
            assertEquals(4, GaussianAASampleLocations.parseSampleCount(), "8 => clamp a 4");

            System.setProperty("organellium.render.aaSamples", "0");
            assertEquals(4, GaussianAASampleLocations.parseSampleCount(), "0 => clamp a 4");

            System.setProperty("organellium.render.aaSamples", "abc");
            assertEquals(4, GaussianAASampleLocations.parseSampleCount(), "parseo fallido => 4");
        } finally {
            if (previous == null) {
                System.clearProperty("organellium.render.aaSamples");
            } else {
                System.setProperty("organellium.render.aaSamples", previous);
            }
        }
    }

    @Test
    void samplesBitMatchesCount() {
        assertEquals(2, org.lwjgl.vulkan.VK11.VK_SAMPLE_COUNT_2_BIT);
        assertEquals(4, org.lwjgl.vulkan.VK11.VK_SAMPLE_COUNT_4_BIT);
        assertEquals(GaussianAASampleLocations.samplesBit(2), org.lwjgl.vulkan.VK11.VK_SAMPLE_COUNT_2_BIT);
        assertEquals(GaussianAASampleLocations.samplesBit(4), org.lwjgl.vulkan.VK11.VK_SAMPLE_COUNT_4_BIT);
        assertEquals(GaussianAASampleLocations.samplesBit(1), org.lwjgl.vulkan.VK11.VK_SAMPLE_COUNT_1_BIT);
        assertEquals(GaussianAASampleLocations.samplesBit(3), org.lwjgl.vulkan.VK11.VK_SAMPLE_COUNT_1_BIT);
    }

    @Test
    void basePatternIsInsidePixelAndDeviceRange() {
        for (int spp : new int[]{2, 4}) {
            for (int i = 0; i < spp; i++) {
                float x = GaussianAASampleLocations.baseX(i, spp);
                float y = GaussianAASampleLocations.baseY(i, spp);
                assertTrue(x > 0.0f && x < 1.0f, "x fuera del pixel: " + x + " (spp=" + spp + ")");
                assertTrue(y > 0.0f && y < 1.0f, "y fuera del pixel: " + y + " (spp=" + spp + ")");
                assertTrue(x <= GaussianAASampleLocations.COORD_SAFE_MAX, "x fuera del rango device: " + x);
                assertTrue(y <= GaussianAASampleLocations.COORD_SAFE_MAX, "y fuera del rango device: " + y);
            }
        }
    }

    @Test
    void jitteredPositionsStayInRangeOverManyFrames() {
        // El jitter es GLOBAL y acotado (+-0.10): tras muchos frames las posiciones
        // SIGUEN dentro del rango del device (0, 0.9375] y estrictamente dentro
        // del pixel (0,1). Si no, el driver recibiria posiciones invalidas (VU).
        for (int frame = 0; frame < 512; frame++) {
            GaussianAASampleLocations.advanceFrame();
            for (int spp : new int[]{2, 4}) {
                for (int i = 0; i < spp; i++) {
                    float x = GaussianAASampleLocations.sampleX(i, spp);
                    float y = GaussianAASampleLocations.sampleY(i, spp);
                    assertTrue(x > 0.0f && x < 1.0f, "x jitter fuera del pixel: " + x);
                    assertTrue(y > 0.0f && y < 1.0f, "y jitter fuera del pixel: " + y);
                    assertTrue(x <= GaussianAASampleLocations.COORD_SAFE_MAX, "x jitter fuera del rango: " + x);
                    assertTrue(y <= GaussianAASampleLocations.COORD_SAFE_MAX, "y jitter fuera del rango: " + y);
                }
            }
        }
    }

    @Test
    void jitterActuallyMovesThePattern() {
        // Sin variacion no hay ciclado temporal = sin AA temporal (trampa silenciosa).
        GaussianAASampleLocations.advanceFrame();
        float x0 = GaussianAASampleLocations.sampleX(0, 4);
        boolean moved = false;
        for (int frame = 0; frame < 200; frame++) {
            GaussianAASampleLocations.advanceFrame();
            if (Math.abs(GaussianAASampleLocations.sampleX(0, 4) - x0) > 1.0E-4f) {
                moved = true;
                break;
            }
        }
        assertTrue(moved, "el jitter nunca movio el patron en 200 frames");
    }

    @Test
    void flagMasterIsOffByDefaultInTestJvm() {
        // Kill-switch: la JVM de tests NO debe recibir el flag (contaminacion entre
        // corridas - mismo contrato que GaussianAATest).
        String v = System.getProperty("organellium.render.gaussianAA");
        assertTrue(v == null || !"true".equalsIgnoreCase(v),
                "el flag llego como true a la JVM de tests: " + v);
    }
}
