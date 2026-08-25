package team.visceral.organellium.gpu;

import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.util.CubicSpline;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.core.Holder;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * W-GPU G3b-1 GATE: Markers standalone + SPLINES FP32 bit-exactas +
 * INTERPOLATED en modo esquinas (formula EXACTA de NoiseChunk.NoiseInterpolator).
 */
class G3b1BitExactTest {

    private static final int SAMPLES = 100_000;
    private static final long SEED = 1024L;

    private record CellParams(int firstX, int firstY, int firstZ, int cellWidth, int cellHeight) {
    }

    private static boolean gpuAvailable() {
        try {
            return team.visceral.organellium.impl.server.gpu.OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    @Test
    void splinesAndMarkersMatchJavaBitExact() throws Exception {
        Assumptions.assumeTrue(gpuAvailable(), "GPU no disponible - test omitido");
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var dev = team.visceral.organellium.impl.server.gpu.OrganelliumGpuDevice.get();
        assertTrue(dev.runSelfTest(), "selftest fallo");

        NormalNoise na = NormalNoise.create(new LegacyRandomSource(SEED), -7, 1.0, 1.0, 1.0);
        NormalNoise nb = NormalNoise.create(new LegacyRandomSource(SEED + 1), -5, 1.0, 0.0, 1.0);
        DensityFunction leafA = noiseLeaf(na, 0.5, 1.0);
        DensityFunction leafB = noiseLeaf(nb, 1.0, 0.5);

        // ---- spline real vanilla: coordinate=yClampedGradient, puntos con derivadas ----
        DensityFunction coordDf = DensityFunctions.yClampedGradient(-64, 320, -1.0, 1.0);
        var coord = new DensityFunctions.Spline.Coordinate(Holder.direct(coordDf));
        CubicSpline<DensityFunctions.Spline.Point,
                DensityFunctions.Spline.Coordinate> spline = CubicSpline.builder(coord)
                .addPoint(-0.75f, 0.25f, 0.5f)
                .addPoint(0.0f, -0.5f, 1.0f)
                .addPoint(0.9f, 2.0f, -0.25f)
                .build();
        DensityFunction splineDf = new DensityFunctions.Spline(spline);

        // arbol combinando spline + markers cache (transparentes standalone) + ap2/mapped
        DensityFunction tree =
                DensityFunctions.add(
                        DensityFunctions.cacheOnce(DensityFunctions.mul(leafA, splineDf)),
                        DensityFunctions.cache2d(
                                DensityFunctions.max(
                                        leafB,
                                        DensityFunctions.map(DensityFunctions.constant(0.8),
                                                DensityFunctions.Mapped.Type.HALF_NEGATIVE))));

        int[] xs = new int[SAMPLES];
        int[] ys = new int[SAMPLES];
        int[] zs = new int[SAMPLES];
        Random rng = new Random(SEED ^ 0xBEEF);
        for (int i = 0; i < SAMPLES; i++) {
            xs[i] = rng.nextInt(-2048, 2048);
            ys[i] = rng.nextInt(-64, 320);   // cruza el rango de la gradient/spline
            zs[i] = rng.nextInt(-2048, 2048);
        }

        checkTree("spline+markers", tree, null, xs, ys, zs);

        // ---- interpolado en modo esquinas ----
        var cp = new CellParams(-64, -32, -64, 4, 8);
        DensityFunction inner =
                DensityFunctions.mul(leafA, DensityFunctions.constant(1.25));
        // La referencia Java compara SOLO el nodo interpolado: el arbol de
        // validacion es exactamente ese nodo (sin envolturas adicionales).
        DensityFunction interpTree =
                DensityFunctions.interpolated(inner);

        var compiled = team.visceral.organellium.impl.server.gpu.OrganelliumDfClCompiler.compile(
                interpTree,
                new team.visceral.organellium.impl.server.gpu.OrganelliumDfClCompiler.CellParams(
                        cp.firstX(), cp.firstY(), cp.firstZ(), cp.cellWidth(), cp.cellHeight()));
        System.out.printf("interpolated: compilado (%d chars)%n", compiled.kernelSource.length());
        try {
            java.nio.file.Files.writeString(java.nio.file.Path.of("build/dfcl-interp.cl"),
                    compiled.kernelSource);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        double[] ref = new double[SAMPLES];
        for (int i = 0; i < SAMPLES; i++) {
            ref[i] = javaInterpolated(inner, cp, xs[i], ys[i], zs[i]);
        }
        double[] gpu = team.visceral.organellium.impl.server.gpu.OrganelliumGpuDfKernels
                .evalTree(compiled, xs, ys, zs);
        assertNotNull(gpu, "interpolated: evalTree retorno null");
        long mismatches = countMismatches("interpolated", ref, gpu);
        assertEquals(0L, mismatches, "PARIDAD ROTA en interpolated");
        System.out.println("G3b-1 GATE PASS: splines FP32 + markers + interpolated bit-exactos.");
    }

    /** Referencia Java del interpolador: formula EXACTA de NoiseChunk.NoiseInterpolator. */
    private static double javaInterpolated(DensityFunction wrapped, CellParams cp,
                                           int ix, int iy, int iz) {
        int ccx = (ix - cp.firstX()) / cp.cellWidth();
        int ccy = (iy - cp.firstY()) / cp.cellHeight();
        int ccz = (iz - cp.firstZ()) / cp.cellWidth();
        int sx = cp.firstX() + ccx * cp.cellWidth();
        int sy = cp.firstY() + ccy * cp.cellHeight();
        int sz = cp.firstZ() + ccz * cp.cellWidth();
        double dx = (double) (ix - sx) / (double) cp.cellWidth();
        double dy = (double) (iy - sy) / (double) cp.cellHeight();
        double dz = (double) (iz - sz) / (double) cp.cellWidth();
        double n000 = wrapped.compute(at(sx, sy, sz));
        double n100 = wrapped.compute(at(sx + cp.cellWidth(), sy, sz));
        double n010 = wrapped.compute(at(sx, sy + cp.cellHeight(), sz));
        double n110 = wrapped.compute(at(sx + cp.cellWidth(), sy + cp.cellHeight(), sz));
        double n001 = wrapped.compute(at(sx, sy, sz + cp.cellWidth()));
        double n101 = wrapped.compute(at(sx + cp.cellWidth(), sy, sz + cp.cellWidth()));
        double n011 = wrapped.compute(at(sx, sy + cp.cellHeight(), sz + cp.cellWidth()));
        double n111 = wrapped.compute(at(sx + cp.cellWidth(), sy + cp.cellHeight(), sz + cp.cellWidth()));
        // NoiseInterpolator: updateForY/updateForX/updateForZ == Mth.lerp3 con estos deltas
        return Mth.lerp3(dx, dy, dz, n000, n100, n010, n110, n001, n101, n011, n111);
    }

    private static long countMismatches(String label, double[] ref, double[] gpu) {
        long mismatches = 0;
        int firstBad = -1;
        for (int i = 0; i < ref.length; i++) {
            if (Double.doubleToRawLongBits(ref[i]) != Double.doubleToRawLongBits(gpu[i])) {
                if (firstBad < 0) firstBad = i;
                mismatches++;
            }
        }
        System.out.printf("%s: mismatches=%d/%d%n", label, mismatches, ref.length);
        if (mismatches > 0 && firstBad >= 0) {
            System.out.printf("  idx=%d java=%.20e gpu=%.20e%n", firstBad, ref[firstBad], gpu[firstBad]);
        }
        return mismatches;
    }

    private void checkTree(String label, DensityFunction tree, CellParams ignored,
                           int[] xs, int[] ys, int[] zs) {
        var compiled = team.visceral.organellium.impl.server.gpu.OrganelliumDfClCompiler.compile(tree);
        System.out.printf("%s: compilado (%d chars)%n", label, compiled.kernelSource.length());
        try {
            java.nio.file.Files.writeString(java.nio.file.Path.of("build/dfcl-" + label + ".cl"),
                    compiled.kernelSource);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        int n = xs.length;
        double[] ref = new double[n];
        for (int i = 0; i < n; i++) {
            ref[i] = tree.compute(team.visceral.organellium.impl.server.gpu.OrganelliumDfClCompiler
                    .contextAt(xs[i], ys[i], zs[i]));
        }
        double[] gpu = team.visceral.organellium.impl.server.gpu.OrganelliumGpuDfKernels
                .evalTree(compiled, xs, ys, zs);
        assertNotNull(gpu, label + ": evalTree retorno null");
        long mismatches = countMismatches(label, ref, gpu);
        assertEquals(0L, mismatches, "PARIDAD ROTA en " + label);
    }

    private static DensityFunction.FunctionContext at(int x, int y, int z) {
        return team.visceral.organellium.impl.server.gpu.OrganelliumDfClCompiler.contextAt(x, y, z);
    }

    private static DensityFunction noiseLeaf(NormalNoise nn, double xzScale, double yScale) throws Exception {
        var fParams = NormalNoise.class.getDeclaredField("parameters");
        fParams.setAccessible(true);
        Object params = fParams.get(nn);
        Constructor<DensityFunction.NoiseHolder> hc =
                (Constructor<DensityFunction.NoiseHolder>) DensityFunction.NoiseHolder.class
                        .getDeclaredConstructor(net.minecraft.core.Holder.class, NormalNoise.class);
        hc.setAccessible(true);
        Object holder = hc.newInstance(Holder.direct(params), nn);
        Constructor<DensityFunctions.Noise> nc =
                (Constructor<DensityFunctions.Noise>) DensityFunctions.Noise.class
                        .getDeclaredConstructor(DensityFunction.NoiseHolder.class,
                                double.class, double.class);
        nc.setAccessible(true);
        return nc.newInstance(holder, xzScale, yScale);
    }
}
