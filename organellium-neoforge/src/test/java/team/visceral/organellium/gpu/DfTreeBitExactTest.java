package team.visceral.organellium.gpu;

import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * W-GPU G3b-0 GATE: compilador DF->CL bit-exacto sobre arbol real vanilla.
 * Ejercita TODOS los nodos puros soportados: Constant, YClampedGradient, Noise,
 * RangeChoice, Ap2 (ADD/MUL/MIN/MAX), Mapped (6 transforms).
 */
class DfTreeBitExactTest {

    private static final int SAMPLES = 100_000;
    private static final long SEED = 1024L;

    private static boolean gpuAvailable() {
        try {
            return team.visceral.organellium.impl.server.gpu.OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Hoja de ruido real: NoiseHolder directo con NormalNoise construido sin registry. */
    private static DensityFunction noiseLeaf(NormalNoise nn, double xzScale, double yScale) throws Exception {
        Class<?> npc = Class.forName("net.minecraft.world.level.levelgen.synth.NormalNoise$NoiseParameters");
        // Holder.direct(params) requiere la instancia; extraer del propio noise via reflection:
        var fParams = NormalNoise.class.getDeclaredField("parameters");
        fParams.setAccessible(true);
        Object params = fParams.get(nn);
        var holderCtor = DensityFunction.NoiseHolder.class.getDeclaredConstructor(
                net.minecraft.core.Holder.class, NormalNoise.class);
        holderCtor.setAccessible(true);
        Object holder = holderCtor.newInstance(net.minecraft.core.Holder.direct(params), nn);
        var ctor = DensityFunctions.Noise.class.getDeclaredConstructor(
                DensityFunction.NoiseHolder.class, double.class, double.class);
        ctor.setAccessible(true);
        return (DensityFunction) ctor.newInstance(holder, xzScale, yScale);
    }

    @Test
    void compiledDfTreeMatchesJavaBitExact() throws Exception {
        Assumptions.assumeTrue(gpuAvailable(), "GPU no disponible - test omitido");
        // DensityFunctions registra codecs en BuiltInRegistries en <clinit>: requiere bootstrap.
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var dev = team.visceral.organellium.impl.server.gpu.OrganelliumGpuDevice.get();
        assertTrue(dev.runSelfTest(), "selftest fallo");

        RandomSource rsA = new LegacyRandomSource(SEED);
        RandomSource rsB = new LegacyRandomSource(SEED + 1);
        NormalNoise na = NormalNoise.create(rsA, -7, 1.0, 1.0, 1.0);
        NormalNoise nb = NormalNoise.create(rsB, -5, 1.0, 0.0, 1.0, 2.0, 1.0);

        DensityFunction leafA = noiseLeaf(na, 0.25, 0.75);
        DensityFunction leafB = noiseLeaf(nb, 1.5, 2.0);

        // Arbol que ejercita todo: add/mul/min/max/rangeChoice/yGradient/mapped(6)/const.
        DensityFunction tree =
                DensityFunctions.add(
                        DensityFunctions.mul(
                                leafA,
                                DensityFunctions.constant(0.75)),
                        DensityFunctions.max(
                                DensityFunctions.yClampedGradient(-64, 320, -1.0, 1.0),
                                DensityFunctions.min(
                                        leafB,
                                        DensityFunctions.rangeChoice(
                                                DensityFunctions.yClampedGradient(0, 128, -1.0, 1.0),
                                                -0.25, 0.5,
                                                DensityFunctions.map(leafA, DensityFunctions.Mapped.Type.ABS),
                                                DensityFunctions.map(leafB, DensityFunctions.Mapped.Type.HALF_NEGATIVE)))));

        // Segundo arbol con los transforms restantes: SQUARE/CUBE/QUARTER/SQUEEZE.
        DensityFunction tree2 =
                DensityFunctions.add(
                        DensityFunctions.map(DensityFunctions.map(leafB, DensityFunctions.Mapped.Type.SQUARE),
                                DensityFunctions.Mapped.Type.SQUEEZE),
                        DensityFunctions.mul(
                                DensityFunctions.map(tree, DensityFunctions.Mapped.Type.CUBE),
                                DensityFunctions.map(DensityFunctions.constant(-4.5),
                                        DensityFunctions.Mapped.Type.QUARTER_NEGATIVE)));

        Random rng = new Random(SEED ^ 0xDFA11);
        int[] xs = new int[SAMPLES];
        int[] ys = new int[SAMPLES];
        int[] zs = new int[SAMPLES];
        for (int i = 0; i < SAMPLES; i++) {
            xs[i] = rng.nextInt(-4096, 4096);
            ys[i] = rng.nextInt(-64, 320);
            zs[i] = rng.nextInt(-4096, 4096);
        }

        checkTree("tree1", tree, xs, ys, zs);
        checkTree("tree2", tree2, xs, ys, zs);

        System.out.println("G3b-0 GATE PASS: ambos arboles bit-exactos sobre " + SAMPLES + " puntos.");
    }

    private void checkTree(String label, DensityFunction tree, int[] xs, int[] ys, int[] zs) {
        long t0 = System.nanoTime();
        var compiled = team.visceral.organellium.impl.server.gpu.OrganelliumDfClCompiler.compile(tree);
        team.visceral.organellium.impl.server.gpu.OrganelliumGpuDfKernels.prepare(compiled);
        long compileMs = (System.nanoTime() - t0) / 1_000_000;
        System.out.printf("%s: compilado en %d ms%n", label, compileMs);

        int n = xs.length;
        double[] ref = new double[n];
        for (int i = 0; i < n; i++) {
            ref[i] = tree.compute(team.visceral.organellium.impl.server.gpu.OrganelliumDfClCompiler
                    .contextAt(xs[i], ys[i], zs[i]));
        }

        t0 = System.nanoTime();
        double[] gpu = team.visceral.organellium.impl.server.gpu.OrganelliumGpuDfKernels
                .evalTree(compiled, xs, ys, zs);
        long gpuMs = (System.nanoTime() - t0) / 1_000_000;
        System.out.printf("%s: GPU eval %d ms%n", label, gpuMs);

        assertNotNull(gpu, label + ": evalTree retorno null");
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
}
