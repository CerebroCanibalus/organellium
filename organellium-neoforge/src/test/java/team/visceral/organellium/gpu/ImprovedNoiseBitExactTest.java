package team.visceral.organellium.gpu;

import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * W-GPU G2 GATE: paridad BIT-EXACTA del kernel ImprovedNoise OpenCL FP64
 * contra ImprovedNoise vanilla Java.
 *
 * <p>Gate del plan: 100% bit-exacto (Double.doubleToRawLongBits) o NO se avanza a G3.
 * Si no hay GPU disponible en el entorno, el test se SALTA (assumption) — no falla,
 * porque el fallback Tier 2 es comportamiento válido.
 */
class ImprovedNoiseBitExactTest {

    private static final int SAMPLES = 150_000;
    private static final long[] SEEDS = {1024L, -777L, 42L, Long.MAX_VALUE / 7919};

    private static boolean gpuAvailable() {
        try {
            return team.visceral.organellium.impl.server.gpu.OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    @Test
    void improvedNoiseGpuMatchesJavaBitExact() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL con fp64 no disponible - Tier 2 activo, test omitido");

        var dev = team.visceral.organellium.impl.server.gpu.OrganelliumGpuDevice.get();
        assertTrue(dev.runSelfTest(), "selftest del dispositivo fallo");

        long totalSamples = 0;
        long totalMismatches = 0;

        for (long seed : SEEDS) {
            RandomSource rs = new LegacyRandomSource(seed);
            ImprovedNoise noise = new ImprovedNoise(rs);

            // Puntos deterministas: rango worldgen realista + extremos fraccionarios.
            Random rng = new Random(seed ^ 0x5EED_1234);
            double[] xs = new double[SAMPLES];
            double[] ys = new double[SAMPLES];
            double[] zs = new double[SAMPLES];
            for (int i = 0; i < SAMPLES; i++) {
                int mode = i % 4;
                switch (mode) {
                    case 0 -> { // coordenadas worldgen tipicas
                        xs[i] = rng.nextInt(-2048, 2048) + rng.nextDouble();
                        ys[i] = rng.nextInt(-64, 320) + rng.nextDouble();
                        zs[i] = rng.nextInt(-2048, 2048) + rng.nextDouble();
                    }
                    case 1 -> { // cerca de fronteras de celda (floor critico)
                        xs[i] = Math.floor(rng.nextDouble() * 100) + 1e-9;
                        ys[i] = Math.floor(rng.nextDouble() * 100) - 1e-9;
                        zs[i] = Math.floor(rng.nextDouble() * 100);
                    }
                    case 2 -> { // negativos y valores grandes
                        xs[i] = -rng.nextDouble() * 4096;
                        ys[i] = -rng.nextDouble() * 512;
                        zs[i] = -rng.nextDouble() * 4096;
                    }
                    default -> { // densidad alta (octavas multiplican escala)
                        xs[i] = (rng.nextDouble() - 0.5) * 16384;
                        ys[i] = (rng.nextDouble() - 0.5) * 16384;
                        zs[i] = (rng.nextDouble() - 0.5) * 16384;
                    }
                }
            }

            // Referencia Java.
            double[] ref = new double[SAMPLES];
            for (int i = 0; i < SAMPLES; i++) {
                ref[i] = noise.noise(xs[i], ys[i], zs[i]);
            }

            // GPU.
            long t0 = System.nanoTime();
            double[] gpu = team.visceral.organellium.impl.server.gpu.OrganelliumGpuNoiseKernels
                    .evalImprovedNoise(noise, xs, ys, zs);
            long dtMs = (System.nanoTime() - t0) / 1_000_000;

            assertNotNull(gpu, "evalImprovedNoise retorno null (fallo GPU, ver log)");
            assertEquals(SAMPLES, gpu.length);

            long mismatches = 0;
            long firstBad = -1;
            for (int i = 0; i < SAMPLES; i++) {
                if (Double.doubleToRawLongBits(ref[i]) != Double.doubleToRawLongBits(gpu[i])) {
                    if (firstBad < 0) firstBad = i;
                    mismatches++;
                }
            }
            totalSamples += SAMPLES;
            totalMismatches += mismatches;

            System.out.printf("seed=%d samples=%d mismatches=%d (%d ms)%n",
                    seed, SAMPLES, mismatches, dtMs);
            if (mismatches > 0 && firstBad >= 0) {
                System.out.printf("  primer mismatch idx=%d java=%.20e gpu=%.20e%n",
                        firstBad, ref[(int) firstBad], gpu[(int) firstBad]);
            }
        }

        assertEquals(0, totalMismatches,
                "PARIDAD BIT-EXACTA ROTA: " + totalMismatches + "/" + totalSamples
                        + " muestras difieren - NO avanzar a G3");
        System.out.println("G2 GATE PASS: " + totalSamples + "/" + totalSamples
                + " muestras bit-exactas contra Java vanilla.");
    }
}
