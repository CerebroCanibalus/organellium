package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

import java.util.Arrays;

/**
 * Port of MC's {@code DensityFunctions.BlendAlpha} (1.21.1) — a constant 1.0
 * in this version (chunk blending is always "new world" for the engine).
 * Verified against bytecode 2026-08-12: compute/fillArray/min/max = 1.0.
 */
// [DELTA] — F8.1: BlendAlpha del AST de DFs.
public final class BlendAlpha implements DensityFunction.SimpleFunction {

    public static final BlendAlpha INSTANCE = new BlendAlpha();

    private BlendAlpha() {
    }

    @Override
    public double compute(FunctionContext context) {
        return 1.0;
    }

    @Override
    public void fillArray(double[] array, ContextProvider provider) {
        Arrays.fill(array, 1.0);
    }

    @Override
    public double minValue() {
        return 1.0;
    }

    @Override
    public double maxValue() {
        return 1.0;
    }
}
