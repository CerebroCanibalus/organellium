package team.visceral.organellium.gpu;

import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * W-GPU G3a GATE: paridad BIT-EXACTA del kernel PerlinNoise (octavas) FP64
 * contra vanilla Java. Cubre:
 * - PerlinNoise con varias configs de octavas (incluye amplitudes en 0 -> nulls vanilla)
 * - NormalNoise (composición first+second con factor 1.0181268882175227)
 */
class PerlinOctavesBitExactTest {

    private static final int SAMPLES = 100_000;
    private static final long[] SEEDS = {1024L, -777L, 42L};

    private static boolean gpuAvailable() {
        try {
            return team.visceral.organellium.impl.server.gpu.OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    private void compare(String label, Object noise,
                         java.util.function.BiFunction<Object, Integer, Double> javaEval,
                         java.util.function.Function<int[], double[]> gpuEvalFn,
                         double[] xs, double[] ys, double[] zs) {
        int n = xs.length;
        double[] ref = new double[n];
        for (int i = 0; i < n; i++) {
            ref[i] = javaEval.apply(noise, i);
        }
        double[] gpu = gpuEvalFn.apply(new int[0]);
        assertNotNull(gpu, label + ": eval GPU retorno null");
        long mismatches = 0;
        int firstBad = -1;
        for (int i = 0; i < n; i++) {
            if (Double.doubleToRawLongBits(ref[i]) != Double.doubleToRawLongBits(gpu[i])) {
                if (firstBad < 0) firstBad = i;
                mismatches++;
            }
        }
        System.out.printf("%s: mismatches=%d/%d%n", label, mismatches, n);
        if (mismatches > 0 && firstBad >= 0) {
            System.out.printf("  idx=%d java=%.20e gpu=%.20e%n", firstBad, ref[firstBad], gpu[firstBad]);
        }
        assertEquals(0L, mismatches, "PARIDAD ROTA en " + label);
    }

    @Test
    void perlinAndNormalNoiseGpuMatchJavaBitExact() {
        Assumptions.assumeTrue(gpuAvailable(), "GPU no disponible - test omitido");
        var dev = team.visceral.organellium.impl.server.gpu.OrganelliumGpuDevice.get();
        assertTrue(dev.runSelfTest(), "selftest fallo");

        // Configs representativas: pocas octavas, terrain-like (16 niveles), con huecos.
        List<List<Double>> configs = List.of(
                List.of(1.0, 1.0, 1.0),
                List.of(1.0, 0.0, 1.0),                       // hueco -> nulls vanilla
                List.of(1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0),
                List.of(1.0, 2.0, 4.0, 8.0, 16.0, 32.0, 64.0, 128.0, 256.0,
                        128.0, 64.0, 32.0, 16.0, 8.0, 4.0, 3.0) // perfil tipo terrain
        );

        long total = 0;
        for (long seed : SEEDS) {
            Random rng = new Random(seed ^ 0xA11CE);
            double[] xs = new double[SAMPLES];
            double[] ys = new double[SAMPLES];
            double[] zs = new double[SAMPLES];
            for (int i = 0; i < SAMPLES; i++) {
                xs[i] = (rng.nextDouble() - 0.5) * 8192 + rng.nextInt(-1024, 1024);
                ys[i] = (rng.nextDouble() - 0.5) * 2048 + rng.nextInt(-64, 320);
                zs[i] = (rng.nextDouble() - 0.5) * 8192 + rng.nextInt(-1024, 1024);
            }

            for (List<Double> amps : configs) {
                int firstOctave = -(amps.size() - 1);
                RandomSource rs = new LegacyRandomSource(seed);
                PerlinNoise perlin = PerlinNoise.create(rs, firstOctave,
                        new it.unimi.dsi.fastutil.doubles.DoubleArrayList(amps));

                // FIX: UNA comparacion por config (compare ya itera las 100K muestras).
                // El bucle anterior repetia compare() 100K veces = horas de test.
                final var p = perlin;
                long t0 = System.nanoTime();
                compare("perlin seed=" + seed + " levels=" + amps.size(), perlin,
                        (o, idx) -> p.getValue(xs[idx], ys[idx], zs[idx]),
                        dummy -> team.visceral.organellium.impl.server.gpu.OrganelliumGpuPerlinKernels
                                .evalPerlin(perlin, xs, ys, zs),
                        xs, ys, zs);
                total += SAMPLES;
            }

            // NormalNoise compuesto.
            for (List<Double> amps : configs.subList(0, 2)) {
                int firstOctave = -(amps.size() - 1);
                RandomSource rs = new LegacyRandomSource(seed);
                NormalNoise nn = NormalNoise.create(rs, firstOctave,
                        amps.stream().mapToDouble(Double::doubleValue).toArray());
                final var n = nn;
                long t0n = System.nanoTime();
                compare("normal seed=" + seed + " levels=" + amps.size(), nn,
                        (o, idx) -> n.getValue(xs[idx], ys[idx], zs[idx]),
                        dummy -> evalNormal(nn, xs, ys, zs),
                        xs, ys, zs);
                total += SAMPLES;
            }
        }
        System.out.println("G3a GATE PASS: " + total + " evaluaciones bit-exactas.");
    }

    // ---------- helpers de construccion/reflection ----------

    /** NormalNoise por partes: (first(x,y,z) + second(x*1.018..., ...)) * valueFactor. */
    private static double[] evalNormal(NormalNoise nn, double[] xs, double[] ys, double[] zs) {
        try {
            var fFirst = NormalNoise.class.getDeclaredField("first");
            var fSecond = NormalNoise.class.getDeclaredField("second");
            var fFactor = NormalNoise.class.getDeclaredField("valueFactor");
            fFirst.setAccessible(true);
            fSecond.setAccessible(true);
            fFactor.setAccessible(true);
            var first = (PerlinNoise) fFirst.get(nn);
            var second = (PerlinNoise) fSecond.get(nn);
            double factor = (double) fFactor.get(nn);

            double[] a = team.visceral.organellium.impl.server.gpu.OrganelliumGpuPerlinKernels
                    .evalPerlin(first, xs, ys, zs);
            double[] b = team.visceral.organellium.impl.server.gpu.OrganelliumGpuPerlinKernels
                    .evalPerlin(second, scale(xs), scale(ys), scale(zs));
            if (a == null || b == null) return null;
            double[] out = new double[xs.length];
            for (int i = 0; i < out.length; i++) {
                // Orden exacto vanilla: (a + b) * factor
                out[i] = (a[i] + b[i]) * factor;
            }
            return out;
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    private static double[] scale(double[] in) {
        double[] out = new double[in.length];
        for (int i = 0; i < in.length; i++) {
            out[i] = in[i] * 1.0181268882175227;
        }
        return out;
    }
}
