package team.visceral.organellium.gpu;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * C3 GATE (el coral): <b>LA MONDA</b> (el volumen bajo la corona) == la referencia de CPU.
 *
 * <p>La monda decide "roca o aire" por bloque, con la regla: por encima de la corona =&gt; aire;
 * en la banda (los K bloques bajo la corona) =&gt; roca (la superficie coherente); por debajo =&gt;
 * la regla de vanilla (las cavernas siguen cavando).
 *
 * <p>Se prueba con K=0 (la monda TIENE que ser exactamente la regla de vanilla) y con K=2 (la
 * banda coherente), y con una columna sin superficie.
 */
class MondaTest {

    private static boolean gpuAvailable() {
        try {
            return team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    @Test
    void mondaGpuMatchesCpu() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");
        var dev = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get();

        final int blocksX = 16;
        final int blocksY = 32;
        final int blocksZ = 16;
        final int n = blocksX * blocksY * blocksZ;
        final int nCols = blocksX * blocksZ;

        Random rng = new Random(0x30DDA_2021L);
        float[] field = new float[n];
        for (int i = 0; i < n; i++) {
            field[i] = (float) ((rng.nextDouble() - 0.5) * 4.0);
        }
        // La corona: alturas variadas (y una columna sin superficie).
        int[] heights = new int[nCols];
        for (int c = 0; c < nCols; c++) {
            heights[c] = (c == 42) ? -1 : (rng.nextInt(blocksY));
        }

        for (int banda : new int[]{0, 2}) {
            byte[] mask = new byte[n];
            team.visceral.organellium.worldgen.gpu.OrganelliumGpuMonda.calcular(
                    dev, field, null, heights, blocksX, blocksY, blocksZ, banda, 0.0, mask);
            byte[] expected = team.visceral.organellium.worldgen.gpu.OrganelliumGpuMonda
                    .calcularEnCpu(field, null, heights, blocksX, blocksY, blocksZ, banda, 0.0);
            assertArrayEquals(expected, mask,
                    "la monda de la GPU != la referencia de CPU (banda=" + banda + ")");
        }
    }

    @Test
    void laBarbaHaceRocaDondeElCampoNoDa() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");
        var dev = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get();

        final int blocksX = 4;
        final int blocksY = 16;
        final int blocksZ = 4;
        final int n = blocksX * blocksY * blocksZ;
        final int nCols = blocksX * blocksZ;

        // El campo: TODO negativo (no hay roca por el ruido). La barra (el bigote) pone un
        // positivo en un bloque: la sustancia (medula + bigote) lo hace roca.
        float[] field = new float[n];
        for (int i = 0; i < n; i++) {
            field[i] = -1.0f;
        }
        float[] beard = new float[n];
        int bx = 1;
        int by = 5;
        int bz = 2;
        beard[bx + blocksX * (by + blocksY * bz)] = 2.0f;
        int[] heights = new int[nCols];
        for (int c = 0; c < nCols; c++) {
            heights[c] = 12;   // una corona por encima de todo
        }

        byte[] mask = new byte[n];
        team.visceral.organellium.worldgen.gpu.OrganelliumGpuMonda.calcular(
                dev, field, beard, heights, blocksX, blocksY, blocksZ, 0, 0.0, mask);
        byte[] expected = team.visceral.organellium.worldgen.gpu.OrganelliumGpuMonda
                .calcularEnCpu(field, beard, heights, blocksX, blocksY, blocksZ, 0, 0.0);
        assertArrayEquals(expected, mask, "la monda con barba != la referencia de CPU");
        assertEquals(1, mask[bx + blocksX * (by + blocksY * bz)],
                "la barba tiene que hacer roca (la sustancia es medula + bigote)");
        assertEquals(0, mask[bx + blocksX * ((by - 1) + blocksY * bz)],
                "la barba solo afecta al bloque donde esta");
    }

    @Test
    void laBandaRellenaLaBocaDeLaCuevaYEncimaNoHayNada() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");
        var dev = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get();

        final int blocksX = 4;
        final int blocksY = 16;
        final int blocksZ = 4;
        final int n = blocksX * blocksY * blocksZ;
        final int nCols = blocksX * blocksZ;

        // El campo: positivo SOLO en la corona (h) y negativo en todo lo demas => lo que hay
        // justo debajo de la corona es la BOCA DE UNA CUEVA (el campo negativo).
        float[] field = new float[n];
        for (int i = 0; i < n; i++) {
            field[i] = -1.0f;
        }
        int x = 1;
        int z = 2;
        int h = 10;
        field[x + blocksX * (h + blocksY * z)] = 1.0f;    // la corona (el unico positivo)
        int[] heights = new int[nCols];
        heights[x + blocksX * z] = h;

        byte[] mask = new byte[n];
        team.visceral.organellium.worldgen.gpu.OrganelliumGpuMonda.calcular(
                dev, field, null, heights, blocksX, blocksY, blocksZ, 2, 0.0, mask);
        assertEquals(1, mask[x + blocksX * (h + blocksY * z)], "la corona debe ser roca");
        assertEquals(1, mask[x + blocksX * ((h - 1) + blocksY * z)],
                "la banda debe ser roca (la coherencia cierra la boca de la cueva)");
        // Con K=0 la monda es la regla EXACTA de vanilla: la boca de la cueva se queda abierta.
        byte[] mask0 = new byte[n];
        team.visceral.organellium.worldgen.gpu.OrganelliumGpuMonda.calcular(
                dev, field, null, heights, blocksX, blocksY, blocksZ, 0, 0.0, mask0);
        assertEquals(0, mask0[x + blocksX * ((h - 1) + blocksY * z)],
                "con K=0 la monda es la regla de vanilla: la boca de la cueva se queda abierta");
        // Y por encima de la corona no hay nada (la corona es el bloque positivo mas alto: por
        // definicion el campo ahi es <= 0, asi que esa regla no cambia nada).
        assertEquals(0, mask[x + blocksX * ((h + 1) + blocksY * z)], "encima de la corona: aire");
    }
}
