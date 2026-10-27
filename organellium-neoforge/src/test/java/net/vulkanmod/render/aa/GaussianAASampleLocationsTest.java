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
    void sampleCountFlagClampsToTwoFourOrEight() {
        // [DELTA 2026-10-15] El flag aaSamples acepta 2|4|8 (8 = nivel "Muy alto": el device
        // soporta 8 y el patron custom BASE8_* existe); cualquier otro (o parseo fallido) => 4.
        String previous = System.getProperty("organellium.render.aaSamples");
        try {
            System.clearProperty("organellium.render.aaSamples");
            assertEquals(4, GaussianAASampleLocations.parseSampleCount(), "default 4");

            System.setProperty("organellium.render.aaSamples", "2");
            assertEquals(2, GaussianAASampleLocations.parseSampleCount(), "2 es valido");

            System.setProperty("organellium.render.aaSamples", "4");
            assertEquals(4, GaussianAASampleLocations.parseSampleCount(), "4 es valido");

            System.setProperty("organellium.render.aaSamples", "8");
            assertEquals(8, GaussianAASampleLocations.parseSampleCount(), "8 es valido (Muy alto)");

            System.setProperty("organellium.render.aaSamples", "16");
            assertEquals(4, GaussianAASampleLocations.parseSampleCount(), "16 => clamp a 4");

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
    void eightSamplePatternKeepsSampleZeroAtCenterAndStaysInRange() {
        // [DELTA 2026-10-15] El patron de 8 muestras debe cumplir lo MISMO que 4x:
        //  (a) muestra 0 en el CENTRO exacto: el resolve lee texelFetch(MsaaColor, px, 0) para
        //      los pixeles sin AA y el shader corre POR PIXEL => si la muestra 0 no esta en el
        //      centro, el readout se desplaza y vuelve la linea de 1px en cada costura;
        //  (b) TODAS las posiciones dentro del rango seguro del device (<= COORD_SAFE_MAX).
        assertEquals(0.5f, GaussianAASampleLocations.baseX(0, 8), 1.0e-6f, "muestra 0 X en el centro");
        assertEquals(0.5f, GaussianAASampleLocations.baseY(0, 8), 1.0e-6f, "muestra 0 Y en el centro");
        for (int i = 0; i < 8; i++) {
            float x = GaussianAASampleLocations.baseX(i, 8);
            float y = GaussianAASampleLocations.baseY(i, 8);
            org.junit.jupiter.api.Assertions.assertTrue(
                    x >= 0.0f && x <= GaussianAASampleLocations.COORD_SAFE_MAX, "X fuera de rango en i=" + i + ": " + x);
            org.junit.jupiter.api.Assertions.assertTrue(
                    y >= 0.0f && y <= GaussianAASampleLocations.COORD_SAFE_MAX, "Y fuera de rango en i=" + i + ": " + y);
        }
    }

    @Test
    void samplesBitMatchesCount() {
        assertEquals(2, org.lwjgl.vulkan.VK11.VK_SAMPLE_COUNT_2_BIT);
        assertEquals(4, org.lwjgl.vulkan.VK11.VK_SAMPLE_COUNT_4_BIT);
        assertEquals(GaussianAASampleLocations.samplesBit(2), org.lwjgl.vulkan.VK11.VK_SAMPLE_COUNT_2_BIT);
        assertEquals(GaussianAASampleLocations.samplesBit(4), org.lwjgl.vulkan.VK11.VK_SAMPLE_COUNT_4_BIT);
        // [DELTA 2026-10-15] 8 muestras (nivel "Muy alto"): el bit debe ser el de 8, NO el de 4
        // (un bit equivocado crearia el framebuffer con otro conteo del que cree el patron).
        assertEquals(GaussianAASampleLocations.samplesBit(8), org.lwjgl.vulkan.VK11.VK_SAMPLE_COUNT_8_BIT);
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
    void jitterIsDisabledSoSampleZeroStaysAtThePixelCenter() {
        // [DELTA PlaneEdgeAA 2026-10-14] CONTRATO INVERTIDO A PROPOSITO (antes:
        // jitterActuallyMovesThePattern). El jitter movia TODAS las posiciones, incluida la
        // muestra 0 => el resolve (que lee sample 0 para los pixeles SIN AA) dejaba de
        // muestrear el centro del pixel. El eje temporal ya estaba medido como sin aporte
        // (docs/architecture/aa-gaussian.md).
        float x0 = GaussianAASampleLocations.sampleX(0, 4);
        float y0 = GaussianAASampleLocations.sampleY(0, 4);
        for (int frame = 0; frame < 50; frame++) {
            GaussianAASampleLocations.advanceFrame();
            assertEquals(x0, GaussianAASampleLocations.sampleX(0, 4), 1.0E-6f,
                    "el jitter volvio a mover la muestra 0");
            assertEquals(y0, GaussianAASampleLocations.sampleY(0, 4), 1.0E-6f,
                    "el jitter volvio a mover la muestra 0");
        }
    }

    @Test
    void laMuestraCeroEstaEnElCentroDelPixel() {
        // REGRESION del bug de la "linea sutil en cada costura de bloque": el resolve lee
        // la muestra 0 para los pixeles SIN AA y el shader corre POR PIXEL => si la muestra
        // 0 no esta en el centro, en un pixel que cruza dos triangulos (una costura) se
        // escribe el color del bloque VECINO. El patron ESTANDAR del driver (2x =
        // (0.75,0.75)/(0.25,0.25)) no tenia ninguna muestra en el centro: de ahi el
        // desplazamiento de +0.25px en x e y de toda la imagen.
        for (int spp : new int[]{2, 4}) {
            assertEquals(0.5f, GaussianAASampleLocations.sampleX(0, spp), 1.0E-6f,
                    "sample 0 fuera del centro en x (spp=" + spp + ")");
            assertEquals(0.5f, GaussianAASampleLocations.sampleY(0, spp), 1.0E-6f,
                    "sample 0 fuera del centro en y (spp=" + spp + ")");
        }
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
