package team.visceral.organellium.gpu;

import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * C1.2 GATE (el coral): <b>LA MEDULA</b> (el campo por bloque, en la GPU) == la referencia de
 * CPU, BIT A BIT.
 *
 * <p>La medula es la pieza que hace viable el coral: en vez de evaluar el ruido en cada bloque
 * (8 esquinas por bloque = 8x el trabajo, que es lo que hacia el camino GPU 10x mas lento que
 * la CPU), las esquinas ya estan en el lattice y aqui solo se interpolan.
 *
 * <p>La referencia se calcula con el ALGEBRA DE VANILLA ({@code Mth.lerp3}) sobre el MISMO
 * lattice sintetico => la prueba aísla lo que tiene que estar bien: la geometria del lattice, el
 * orden de las esquinas, el algebra de la interpolacion y la combinacion del arbol. El ruido
 * (las esquinas) no entra: aqui son valores sinteticos.
 *
 * <p>Se usa {@code DensityFunctions.interpolated(wrapped)} (publico en vanilla) para construir
 * un arbol con hojas interpoladas sin necesitar el mundo.
 */
class MedulaSlotsTest {

    private static boolean gpuAvailable() {
        try {
            return team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    @Test
    void medulaGpuMatchesCpuBitExact() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");
        // Las density functions de vanilla tocan los registros => hay que arrancarlos (el shim
        // que ya usan los otros tests del proyecto: sin el, `Blocks` no se inicializa).
        team.visceral.organellium.support.TestBootstrap.vanilla();

        // Geometria pequena pero REAL: celdas de 4 bloques en X/Z y 8 en Y (las de vanilla).
        final int cellW = 4;
        final int cellH = 8;
        final int blocksX = 8;   // 2 celdas
        final int blocksY = 16;  // 2 celdas
        final int blocksZ = 8;   // 2 celdas
        final int nx = blocksX / cellW + 1;   // 3
        final int ny = blocksY / cellH + 1;   // 3
        final int nz = blocksZ / cellW + 1;   // 3
        final int latSize = nx * ny * nz;
        final int nBlocks = blocksX * blocksY * blocksZ;

        // Dos fillers (hojas interpoladas) + una combinacion no trivial.
        DensityFunction fillerA = DensityFunctions.constant(0.0);
        DensityFunction fillerB = DensityFunctions.constant(0.0);
        DensityFunction tree = DensityFunctions.add(
                DensityFunctions.interpolated(fillerA),
                DensityFunctions.mul(DensityFunctions.interpolated(fillerB),
                        DensityFunctions.constant(2.0)));

        var sp = new team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler.SlotParams(
                0, 0, 0, cellW, cellH, nx, ny, nz, latSize, blocksX, blocksY, blocksZ);
        var compiled = team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler
                .compileSlots(tree, sp);
        assertEquals(2, compiled.fillerOrder.size(),
                "el arbol debe tener 2 hojas interpoladas (2 fillers en el lattice)");
        // Volcar el CL generado (diagnostico: sin ver el codigo emitido no se depura nada).
        try {
            java.nio.file.Files.createDirectories(java.nio.file.Path.of("build"));
            java.nio.file.Files.writeString(java.nio.file.Path.of("build/medula_kernel.cl"),
                    compiled.kernelSource);
        } catch (Exception e) {
            System.out.println("[medula] no pude volcar el kernel: " + e);
        }

        // El lattice: valores sinteticos (magnitud de una densidad) en el orden del lattice
        // (i + nx*k + nx*nz*j, con i=X, k=Z, j=Y).
        Random rng = new Random(0x4EDA_1A0L);
        float[][] lattices = new float[2][latSize];
        for (int f = 0; f < 2; f++) {
            for (int i = 0; i < latSize; i++) {
                lattices[f][i] = (float) ((rng.nextDouble() - 0.5) * 2000.0);
            }
        }

        // La referencia de CPU: el algebra de vanilla, con el MISMO lattice.
        float[] expected = new float[nBlocks];
        for (int b = 0; b < nBlocks; b++) {
            int x = b % blocksX;
            int y = (b / blocksX) % blocksY;
            int z = b / (blocksX * blocksY);
            int cx = x / cellW;
            int cy = y / cellH;
            int cz = z / cellW;
            double dx = (double) (x - cx * cellW) / (double) cellW;
            double dy = (double) (y - cy * cellH) / (double) cellH;
            double dz = (double) (z - cz * cellW) / (double) cellW;
            float lx = lerp3AtF(lattices[0], nx, ny, nz, cx, cy, cz, dx, dy, dz);
            float ly = lerp3AtF(lattices[1], nx, ny, nz, cx, cy, cz, dx, dy, dz);
            expected[b] = lx + 2.0f * ly;   // el arbol: add(interp(A), mul(interp(B), 2))
        }

        var session = new team.visceral.organellium.worldgen.gpu.OrganelliumGpuMedula.Session(
                compiled, sp);
        float[] got = session.upsample(lattices, nBlocks);

        long mismatches = 0;
        StringBuilder sample = new StringBuilder();
        for (int i = 0; i < nBlocks; i++) {
            if (Float.floatToRawIntBits(got[i]) != Float.floatToRawIntBits(expected[i])) {
                mismatches++;
                if (sample.length() < 400) {
                    sample.append(String.format(" [b=%d x=%d y=%d z=%d gpu=%.17g cpu=%.17g]",
                            i, i % blocksX, (i / blocksX) % blocksY, i / (blocksX * blocksY),
                            got[i], expected[i]));
                }
            }
        }
        assertEquals(0, mismatches,
                "la medula de la GPU difiere de la referencia de CPU en " + mismatches + " de "
                        + nBlocks + " bloques (tiene que ser 0: bit a bit)." + sample);
    }

    /**
     * El {@code Mth.lerp3} de vanilla sobre el lattice, con el indice {@code i + nx*k + nx*nz*j}
     * (i=X, k=Z, j=Y) y las esquinas en el orden n000, n100, n010, n110, n001, n101, n011, n111.
     */
    private static float lerp3AtF(float[] lat, int nx, int ny, int nz,
                                  int cx, int cy, int cz, double dx, double dy, double dz) {
        float n000 = lat[idx(nx, nz, cx, cy, cz)];
        float n100 = lat[idx(nx, nz, cx + 1, cy, cz)];
        float n010 = lat[idx(nx, nz, cx, cy + 1, cz)];
        float n110 = lat[idx(nx, nz, cx + 1, cy + 1, cz)];
        float n001 = lat[idx(nx, nz, cx, cy, cz + 1)];
        float n101 = lat[idx(nx, nz, cx + 1, cy, cz + 1)];
        float n011 = lat[idx(nx, nz, cx, cy + 1, cz + 1)];
        float n111 = lat[idx(nx, nz, cx + 1, cy + 1, cz + 1)];
        float fdx = (float) dx, fdy = (float) dy, fdz = (float) dz;
        float zXa = lerpF(fdy, lerpF(fdx, n000, n100), lerpF(fdx, n010, n110));
        float zXb = lerpF(fdy, lerpF(fdx, n001, n101), lerpF(fdx, n011, n111));
        return lerpF(fdz, zXa, zXb);
    }

    /** El MISMO algebra de vanilla, en float (el coral es fp32: REGLA del General). */
    private static float lerpF(float delta, float start, float end) {
        return start + delta * (end - start);
    }

    private static int idx(int nx, int nz, int i, int j, int k) {
        return i + nx * k + nx * nz * j;
    }
}
