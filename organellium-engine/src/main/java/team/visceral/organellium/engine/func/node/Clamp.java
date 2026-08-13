package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;
import team.visceral.organellium.engine.func.Mth;

/**
 * Port of MC's {@code DensityFunctions.Clamp} (1.21.1) — clamp to [min,max].
 * Verified against bytecode 2026-08-12: transform = Mth.clamp(value, min, max);
 * bounds = the clamp range itself.
 */
// [DELTA] — F8.1: Clamp del AST de DFs.
public final class Clamp implements PureTransformer {

    private final DensityFunction input;
    private final double minValue;
    private final double maxValue;

    public Clamp(DensityFunction input, double minValue, double maxValue) {
        this.input = input;
        this.minValue = minValue;
        this.maxValue = maxValue;
    }

    @Override
    public double transform(double value) {
        return Mth.clamp(value, minValue, maxValue);
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        return new Clamp(input.mapAll(visitor), minValue, maxValue);
    }

    @Override
    public DensityFunction input() {
        return input;
    }

    @Override
    public double minValue() {
        return minValue;
    }

    @Override
    public double maxValue() {
        return maxValue;
    }
}
