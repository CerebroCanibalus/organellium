package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

import java.util.Arrays;

/**
 * Port of MC's {@code DensityFunctions.BlendOffset} (1.21.1) — a constant 0.0
 * in this version (no old-chunk blending in the engine). Verified against
 * bytecode 2026-08-12: compute/fillArray/min/max = 0.0.
 */
// [DELTA] — F8.1: BlendOffset del AST de DFs.
public final class BlendOffset implements DensityFunction.SimpleFunction {

    public static final BlendOffset INSTANCE = new BlendOffset();

    private BlendOffset() {
    }

    @Override
    public double compute(FunctionContext context) {
        return 0.0;
    }

    @Override
    public void fillArray(double[] array, ContextProvider provider) {
        Arrays.fill(array, 0.0);
    }

    @Override
    public double minValue() {
        return 0.0;
    }

    @Override
    public double maxValue() {
        return 0.0;
    }
}
