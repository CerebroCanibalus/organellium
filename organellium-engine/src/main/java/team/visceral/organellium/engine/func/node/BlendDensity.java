package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * Port of MC's {@code DensityFunctions.BlendDensity} (1.21.1) — applies the
 * blender to the density (identity for new worlds). Verified against bytecode
 * 2026-08-12: transform = context.getBlender().blendDensity(context, value);
 * bounds = -Infinity / +Infinity.
 */
// [DELTA] — F8.1: BlendDensity del AST de DFs.
public final class BlendDensity implements TransformerWithContext {

    private final DensityFunction input;

    public BlendDensity(DensityFunction input) {
        this.input = input;
    }

    @Override
    public double transform(FunctionContext context, double value) {
        return context.getBlender().blendDensity(context, value);
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        return new BlendDensity(input.mapAll(visitor));
    }

    @Override
    public DensityFunction input() {
        return input;
    }

    @Override
    public double minValue() {
        return Double.NEGATIVE_INFINITY;
    }

    @Override
    public double maxValue() {
        return Double.POSITIVE_INFINITY;
    }
}
