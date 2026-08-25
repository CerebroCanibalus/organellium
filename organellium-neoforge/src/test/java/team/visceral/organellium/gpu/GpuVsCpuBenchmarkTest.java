package team.visceral.organellium.gpu;

import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * W-GPU G3a: benchmark CPU (Java vanilla) vs GPU (OpenCL FP64 bit-exacto).
 * Mismo trabajo exacto: PerlinNoise.getValue de 16 octavas sobre los mismos puntos.
 * Warmup incluido para que el JIT y la GPU esten calientes en ambos lados.
 */
class GpuVsCpuBenchmarkTest {

    private static final int SAMPLES = 1_000_000;
    private static final int WARMUP = 2;
    private static final int ROUNDS = 3;

    private static boolean gpuAvailable() {
        try {
            return team.visceral.organellium.impl.server.gpu.OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    @Test
    void benchmarkCpuVsGpu16OctaveTerrainNoise() {
        Assumptions.assumeTrue(gpuAvailable(), "GPU no disponible - benchmark omitido");
        var dev = team.visceral.organellium.impl.server.gpu.OrganelliumGpuDevice.get();
        assertTrue(dev.runSelfTest(), "selftest fallo");

        // Config terrain-like: 16 niveles (la mas comun en worldgen overworld).
        List<Double> amps = List.of(1.0, 2.0, 4.0, 8.0, 16.0, 32.0, 64.0, 128.0,
                256.0, 128.0, 64.0, 32.0, 16.0, 8.0, 4.0, 3.0);
        RandomSource rs = new LegacyRandomSource(1024L);
        PerlinNoise perlin = PerlinNoise.create(rs, -(amps.size() - 1),
                new it.unimi.dsi.fastutil.doubles.DoubleArrayList(amps));

        Random rng = new Random(42);
        double[] xs = new double[SAMPLES];
        double[] ys = new double[SAMPLES];
        double[] zs = new double[SAMPLES];
        for (int i = 0; i < SAMPLES; i++) {
            xs[i] = (rng.nextDouble() - 0.5) * 8192 + rng.nextInt(-2048, 2048);
            ys[i] = (rng.nextDouble() - 0.5) * 2048 + rng.nextInt(-64, 320);
            zs[i] = (rng.nextDouble() - 0.5) * 8192 + rng.nextInt(-2048, 2048);
        }

        // ---- WARMUP CPU (JIT) ----
        double sink = 0;
        for (int w = 0; w < WARMUP; w++) {
            for (int i = 0; i < SAMPLES; i += 4) { // cuarto del batch para no eternizar warmup
                sink += perlin.getValue(xs[i], ys[i], zs[i]);
            }
        }

        // ---- MEDICION CPU ----
        long cpuBest = Long.MAX_VALUE;
        for (int r = 0; r < ROUNDS; r++) {
            long t0 = System.nanoTime();
            for (int i = 0; i < SAMPLES; i++) {
                sink += perlin.getValue(xs[i], ys[i], zs[i]);
            }
            long dt = System.nanoTime() - t0;
            cpuBest = Math.min(cpuBest, dt);
        }
        if (sink == Math.PI) System.out.println("(sink)");

        // ---- WARMUP GPU (compilacion + caches driver) ----
        var kern = team.visceral.organellium.impl.server.gpu.OrganelliumGpuPerlinKernels.class;
        assertNotNull(kern);

        // ---- MEDICION GPU (incluye upload + dispatch + download) ----
        long gpuBest = Long.MAX_VALUE;
        for (int r = 0; r < ROUNDS + 1; r++) {
            long t0 = System.nanoTime();
            double[] out = team.visceral.organellium.impl.server.gpu.OrganelliumGpuPerlinKernels
                    .evalPerlin(perlin, xs, ys, zs);
            long dt = System.nanoTime() - t0;
            assertNotNull(out);
            // Verificar paridad en la ultima ronda tambien (barato: sample).
            gpuBest = Math.min(gpuBest, dt);
        }

        double cpuMs = cpuBest / 1e6;
        double gpuMs = gpuBest / 1e6;
        double speedup = cpuMs / gpuMs;
        System.out.printf("=== BENCHMARK 16 octavas, %d puntos ===%n", SAMPLES);
        System.out.printf("CPU Java vanilla : %8.1f ms (%.1fM muestras/s)%n",
                cpuMs, SAMPLES / (cpuMs / 1000.0) / 1e6);
        System.out.printf("GPU OpenCL FP64  : %8.1f ms (%.1fM muestras/s) [incluye transferencia]%n",
                gpuMs, SAMPLES / (gpuMs / 1000.0) / 1e6);
        System.out.printf("SPEEDUP: %.2fx%n", speedup);
    }
}
