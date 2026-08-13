package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * Port of MC's {@code DensityFunctions.RangeChoice} (1.21.1) — select a branch
 * by the input value in [minInclusive, maxExclusive).
 *
 * <p>Verified against bytecode 2026-08-12: compute evaluates the input, then
 * picks whenInRange when {@code v >= min && v < max}, else whenOutOfRange;
 * bounds are the min/max of the two branches (by range of the input).</p>
 */
// [DELTA] — F8.1: RangeChoice del AST de DFs.
public final class RangeChoice implements DensityFunction {

    private final DensityFunction input;
    private final double minInclusive;
    private final double maxExclusive;
    private final DensityFunction whenInRange;
    private final DensityFunction whenOutOfRange;

    public RangeChoice(DensityFunction input, double minInclusive, double maxExclusive,
                       DensityFunction whenInRange, DensityFunction whenOutOfRange) {
        this.input = input;
        this.minInclusive = minInclusive;
        this.maxExclusive = maxExclusive;
        this.whenInRange = whenInRange;
        this.whenOutOfRange = whenOutOfRange;
    }

    @Override
    public double compute(FunctionContext context) {
        double v = input.compute(context);
        if (v >= minInclusive && v < maxExclusive) {
            return whenInRange.compute(context);
        }
        return whenOutOfRange.compute(context);
    }

    @Override
    public void fillArray(double[] array, ContextProvider provider) {
        input.fillArray(array, provider);
        double[] inRange = new double[array.length];
        double[] outOfRange = new double[array.length];
        whenInRange.fillArray(inRange, provider);
        whenOutOfRange.fillArray(outOfRange, provider);
        for (int i = 0; i < array.length; i++) {
            double v = array[i];
            array[i] = (v >= minInclusive && v < maxExclusive) ? inRange[i] : outOfRange[i];
        }
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        return new RangeChoice(input.mapAll(visitor), minInclusive, maxExclusive,
                whenInRange.mapAll(visitor), whenOutOfRange.mapAll(visitor));
    }

    @Override
    public double minValue() {
        return Math.min(whenInRange.minValue(), whenOutOfRange.minValue());
    }

    @Override
    public double maxValue() {
        return Math.max(whenInRange.maxValue(), whenOutOfRange.maxValue());
    }

    public DensityFunction input() {
        return input;
    }

    public double minInclusive() {
        return minInclusive;
    }

    public double maxExclusive() {
        return maxExclusive;
    }

    public DensityFunction whenInRange() {
        return whenInRange;
    }

    public DensityFunction whenOutOfRange() {
        return whenOutOfRange;
    }
}
