package team.visceral.organellium.gpu;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * C2 GATE (el coral): <b>LA CORONA</b> (el campo de alturas por columna) == la referencia de CPU.
 *
 * <p>La corona decide la altura de la superficie de cada columna (el primer Y, de arriba abajo,
 * con la sustancia positiva). Es la pieza que quita los "copos" de la superficie (el ruido de
 * umbral por bloque) y la que hace que el fp32 no destroce el terreno: la decision es por
 * columna, no por bloque.
 *
 * <p>Se prueban tres casos: el campo normal, una columna SIN superficie (todo por debajo del
 * umbral) y la correccion de la barba (el bigote: un campo que la CPU evalua solo en las cajas
 * de las estructuras y la GPU suma).
 */
class CoronaTest {

    private static boolean gpuAvailable() {
        try {
            return team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    @Test
    void coronaGpuMatchesCpu() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");
        var dev = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get();

        final int blocksX = 16;
        final int blocksY = 32;
        final int blocksZ = 16;
        final int n = blocksX * blocksY * blocksZ;
        final int nCols = blocksX * blocksZ;

        Random rng = new Random(0xC0A0_2021L);
        double[] field = new double[n];
        for (int i = 0; i < n; i++) {
            field[i] = (rng.nextDouble() - 0.5) * 4.0;
        }
        // DOS columnas sin superficie (todo por debajo de 0) y dos con la superficie en el tope.
        for (int z = 0; z < blocksZ; z++) {
            for (int x = 0; x < blocksX; x++) {
                int col = x + blocksX * z;
                if (col == 5 || col == 77) {
                    for (int y = 0; y < blocksY; y++) {
                        field[x + blocksX * (y + blocksY * z)] = -1.0;
                    }
                }
                if (col == 100) {
                    for (int y = 0; y < blocksY; y++) {
                        field[x + blocksX * (y + blocksY * z)] = 1.0;
                    }
                }
            }
        }

        int[] heights = new int[nCols];
        team.visceral.organellium.worldgen.gpu.OrganelliumGpuCorona.calcular(
                dev, field, null, blocksX, blocksY, blocksZ, 0.0, heights);
        int[] expected = team.visceral.organellium.worldgen.gpu.OrganelliumGpuCorona
                .calcularEnCpu(field, null, blocksX, blocksY, blocksZ, 0.0);
        assertArrayEquals(expected, heights,
                "la corona de la GPU != la referencia de CPU (el barrido de la columna)");
        // Las dos columnas sin superficie y la del tope (sanidad del caso).
        assertEquals(-1, heights[5], "una columna sin superficie debe dar -1");
        assertEquals(-1, heights[77], "una columna sin superficie debe dar -1");
        assertEquals(blocksY - 1, heights[100], "una columna solida entera debe dar la cima");
    }

    @Test
    void coronaSumaLaBarba() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");
        var dev = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get();

        final int blocksX = 8;
        final int blocksY = 16;
        final int blocksZ = 8;
        final int n = blocksX * blocksY * blocksZ;
        final int nCols = blocksX * blocksZ;

        // El campo es todo negativo (no hay superficie) y la barba "cava" en un bloque concreto.
        double[] field = new double[n];
        double[] beard = new double[n];
        for (int i = 0; i < n; i++) {
            field[i] = -1.0;
        }
        // La columna (x=3, z=2): la barba la hace positiva en Y=9 => la altura debe ser 9.
        int x = 3;
        int z = 2;
        int y = 9;
        beard[x + blocksX * (y + blocksY * z)] = 3.0;

        int[] heights = new int[nCols];
        team.visceral.organellium.worldgen.gpu.OrganelliumGpuCorona.calcular(
                dev, field, beard, blocksX, blocksY, blocksZ, 0.0, heights);
        int[] expected = team.visceral.organellium.worldgen.gpu.OrganelliumGpuCorona
                .calcularEnCpu(field, beard, blocksX, blocksY, blocksZ, 0.0);
        assertArrayEquals(expected, heights, "la corona con la barba != la referencia de CPU");
        assertEquals(y, heights[x + blocksX * z],
                "la columna con la barba debe dar la altura de la barba");
    }
}
