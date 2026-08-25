package team.visceral.organellium.gpu;

import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * W-GPU G3c GATE: BlendedNoise standalone bit-exacto.
 *
 * El nodo mas grande portado recientemente al compilador DF->CL
 * (tres stacks improved_full main/min/max + blending por smear).
 * Se valida AISLADO antes de confiar en el dentro del arbol overworld real,
 * siguiendo el patron G2/G3a/G3b: sin este gate, un fallo del nodo es
 * indistinguible del resto del arbol en el test end-to-end.
 */
class BlendedNoiseBitExactTest {

    private static final int SAMPLES = 50_000;
    private static final long SEED = 1024L;

    private static boolean gpuAvailable() {
        try {
            return team.visceral.organellium.impl.server.gpu.OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Hoja de ruido real (patron DfTreeBitExactTest): NoiseHolder directo sin registry. */
    private static DensityFunction noiseLeaf(NormalNoise nn, double xzScale, double yScale) throws Exception {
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
    void blendedNoiseGpuMatchesJavaBitExact() throws Exception {
        Assumptions.assumeTrue(gpuAvailable(), "GPU no disponible - test omitido");
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var dev = team.visceral.organellium.impl.server.gpu.OrganelliumGpuDevice.get();
        assertTrue(dev.runSelfTest(), "selftest fallo");

        // Config A: la del overworld real (sloped_cheese):
        // xz_scale=0.25, y_scale=0.125, xz_factor=80, y_factor=160, smear=1
        // Config B: valores distintos para ejercitar caminos alternativos.
        double[][] configs = {
                {0.25, 0.125, 80.0, 160.0, 1.0},
                {1.0, 0.5, 16.0, 32.0, 2.0},
        };
        String[] labels = {"overworld", "alt"};

        Random rng = new Random(SEED);
        int[] xs = new int[SAMPLES], ys = new int[SAMPLES], zs = new int[SAMPLES];
        for (int i = 0; i < SAMPLES; i++) {
            xs[i] = rng.nextInt(4096) - 2048;
            ys[i] = rng.nextInt(384) - 64;
            zs[i] = rng.nextInt(4096) - 2048;
        }

        var parity = team.visceral.cytoplasm.parity.BitExact.class; // referencia explicita libreria

        for (int c = 0; c < configs.length; c++) {
            BlendedNoise bn = BlendedNoise.createUnseeded(
                    configs[c][0], configs[c][1], configs[c][2], configs[c][3], configs[c][4]);

            long t0 = System.nanoTime();
            var compiled = team.visceral.organellium.impl.server.gpu.OrganelliumDfClCompiler.compile(bn);
        team.visceral.organellium.impl.server.gpu.OrganelliumGpuDfKernels.prepare(compiled);
            long compileMs = (System.nanoTime() - t0) / 1_000_000;

            double[] ref = new double[SAMPLES];
            for (int i = 0; i < SAMPLES; i++) {
                ref[i] = bn.compute(team.visceral.organellium.impl.server.gpu.OrganelliumDfClCompiler
                        .contextAt(xs[i], ys[i], zs[i]));
            }
            double[] gpu = team.visceral.organellium.impl.server.gpu.OrganelliumGpuDfKernels
                    .evalTree(compiled, xs, ys, zs);
            assertNotNull(gpu, "evalTree retorno null (GPU fallo) en config " + labels[c]);

            var report = team.visceral.cytoplasm.parity.BitExact.compare(ref, gpu);
            System.out.printf("BlendedNoise[%s]: compilado %d ms - %s%n",
                    labels[c], compileMs, report);
            assertTrue(report.isBitExact(),
                    "PARIDAD ROTA en BlendedNoise[" + labels[c] + "]: " + report);
        }

        // REGRESION colision leafParams (culpable del 44% G3c): blended CON hoja de
        // ruido en el MISMO kernel. Standalone cada uno pasaba; combinados el blended
        // leia la region de la hoja de ruido -> NaN masivo.
        BlendedNoise bnMix = BlendedNoise.createUnseeded(0.25, 0.125, 80.0, 160.0, 1.0);
        NormalNoise nnMix = NormalNoise.create(
                new LegacyRandomSource(SEED + 7), -5, 1.0, 0.0, 1.0, 2.0, 1.0);
        DensityFunction noiseSide = noiseLeaf(nnMix, 0.25, 0.75);
        DensityFunction mixedTree = DensityFunctions.add(bnMix, noiseSide);

        var compiledMix = team.visceral.organellium.impl.server.gpu.OrganelliumDfClCompiler.compile(mixedTree);
        team.visceral.organellium.impl.server.gpu.OrganelliumGpuDfKernels.prepare(compiledMix);
        double[] refMix = new double[SAMPLES];
        for (int i = 0; i < SAMPLES; i++) {
            refMix[i] = mixedTree.compute(team.visceral.organellium.impl.server.gpu
                    .OrganelliumDfClCompiler.contextAt(xs[i], ys[i], zs[i]));
        }
        double[] gpuMix = team.visceral.organellium.impl.server.gpu.OrganelliumGpuDfKernels
                .evalTree(compiledMix, xs, ys, zs);
        assertNotNull(gpuMix, "evalTree null (mixto)");
        var repMix = team.visceral.cytoplasm.parity.BitExact.compare(refMix, gpuMix);
        System.out.println("BlendedNoise[mixto con hoja ruido]: " + repMix);
        assertTrue(repMix.isBitExact(), "PARIDAD ROTA mixta: " + repMix);

        System.out.println("G3c GATE PASS: BlendedNoise standalone + mixto bit-exacto ("
                + (SAMPLES * 3) + " muestras).");
    }
}
