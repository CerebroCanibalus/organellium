package team.visceral.organellium.engine.func.dfc;

import org.junit.jupiter.api.Test;
import team.visceral.organellium.engine.func.DensityFunction;
import team.visceral.organellium.engine.func.DensityFunctions;
import team.visceral.organellium.engine.func.node.Mapped;
import team.visceral.organellium.engine.func.node.RangeChoice;
import team.visceral.organellium.engine.func.node.Spline;
import team.visceral.organellium.engine.func.spline.CubicSpline;
import team.visceral.organellium.engine.synth.NormalNoise;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F8.1 — DFC evalMulti: el plan batch debe ser bit-idéntico a la evaluación
 * recursiva, con slots reutilizados y sin alloc por llamada.
 */
class DfcEvaluatorTest {

    /** Grid context provider: index i -> (x, y, z) with y fixed at 40. */
    private static DensityFunction.ContextProvider grid(int size, int baseY) {
        return new DensityFunction.ContextProvider() {
            @Override
            public DensityFunction.FunctionContext forIndex(int index) {
                int x = index % 16;
                int z = index / 16;
                return new DensityFunction.SinglePointContext(x, baseY, z);
            }

            @Override
            public void fillAllDirectly(double[] array, DensityFunction df) {
                for (int i = 0; i < array.length; i++) {
                    array[i] = df.compute(forIndex(i));
                }
            }
        };
    }

    private static double[] recursive(DensityFunction root, int size) {
        double[] out = new double[size];
        root.fillArray(out, grid(size, 40));
        return out;
    }

    private static double[] compiled(DensityFunction root, int size) {
        DfcEvaluator dfc = DfcEvaluator.compile(root);
        double[] out = new double[size];
        dfc.evaluate(out, grid(size, 40), dfc.newSlotBuffer(size));
        return out;
    }

    @Test
    void pureTreeMatchesRecursive() {
        DensityFunction root = DensityFunctions.add(
                DensityFunctions.mul(DensityFunctions.constant(2.0), DensityFunctions.constant(3.0)),
                DensityFunctions.map(DensityFunctions.constant(-4.0), Mapped.Type.ABS));
        int size = 64;
        double[] a = recursive(root, size);
        double[] b = compiled(root, size);
        assertArrayEquals(a, b, 0.0);
        for (double v : b) {
            assertEquals(10.0, v, 0.0); // 2*3 + |−4| = 10
        }
    }

    @Test
    void noiseTreeMatchesRecursive() {
        // A tree with a context-dependent node (Noise) mixed with pure ops.
        NormalNoise.NoiseParameters p = new NormalNoise.NoiseParameters(-10, 1.0, 0.5);
        DensityFunction root = DensityFunctions.add(
                DensityFunctions.noise(p),
                DensityFunctions.clamp(DensityFunctions.constant(5.0), -1.0, 1.0));
        int size = 256;
        double[] a = recursive(root, size);
        double[] b = compiled(root, size);
        assertArrayEquals(a, b, 0.0);
    }

    @Test
    void rangeChoiceMatchesRecursive() {
        NormalNoise.NoiseParameters p = new NormalNoise.NoiseParameters(-8, 1.0);
        DensityFunction root = new RangeChoice(
                DensityFunctions.noise(p), -0.5, 0.5,
                DensityFunctions.constant(100.0), DensityFunctions.constant(-100.0));
        int size = 256;
        double[] a = recursive(root, size);
        double[] b = compiled(root, size);
        assertArrayEquals(a, b, 0.0);
    }

    @Test
    void splineTreeMatchesRecursive() {
        CubicSpline<Spline.Point, Spline.Coordinate> spline =
                CubicSpline.<Spline.Point, Spline.Coordinate>builder(
                                new Spline.Coordinate(DensityFunctions.noise(
                                        new NormalNoise.NoiseParameters(-6, 1.0))))
                        .addPoint(-1.0F, -0.5F)
                        .addPoint(0.0F, 0.0F)
                        .addPoint(1.0F, 0.5F)
                        .build();
        DensityFunction root = DensityFunctions.spline(spline);
        int size = 256;
        double[] a = recursive(root, size);
        double[] b = compiled(root, size);
        assertArrayEquals(a, b, 0.0);
    }

    @Test
    void slotsAreReused() {
        // A deep pure tree: slot count must be far below node count.
        DensityFunction root = DensityFunctions.constant(1.0);
        for (int i = 0; i < 20; i++) {
            root = DensityFunctions.add(root, root);
        }
        DfcEvaluator dfc = DfcEvaluator.compile(root);
        // 1 + 2 + 4 + ... structure: the tree has ~2^21 nodes but slots ~21.
        assertTrue(dfc.slotCount() <= 32, "slotCount=" + dfc.slotCount());
    }

    @Test
    void deterministicAcrossRuns() {
        NormalNoise.NoiseParameters p = new NormalNoise.NoiseParameters(-10, 1.0, 0.5);
        DensityFunction root = DensityFunctions.add(
                DensityFunctions.noise(p), DensityFunctions.constant(1.0));
        int size = 128;
        DfcEvaluator dfc = DfcEvaluator.compile(root);
        double[] out1 = new double[size];
        double[] out2 = new double[size];
        dfc.evaluate(out1, grid(size, 40), dfc.newSlotBuffer(size));
        dfc.evaluate(out2, grid(size, 40), dfc.newSlotBuffer(size));
        assertArrayEquals(out1, out2, 0.0);
    }
}
