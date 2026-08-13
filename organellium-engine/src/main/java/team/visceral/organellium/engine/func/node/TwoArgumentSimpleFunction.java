package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * Port of MC's {@code DensityFunctions.TwoArgumentSimpleFunction} (1.21.1) —
 * binary operations (add/mul/min/max) with exact bound propagation.
 *
 * <p>Verified against bytecode 2026-08-12: {@code create} computes the bounds
 * per type (ADD: sum; MUL: signed-range product; MIN/MAX: component-wise)
 * and returns an {@link Ap2}.</p>
 */
// [DELTA] — F8.1: TwoArgumentSimpleFunction del AST de DFs.
public interface TwoArgumentSimpleFunction extends DensityFunction {

    enum Type {
        ADD, MUL, MIN, MAX
    }

    static TwoArgumentSimpleFunction create(Type type, DensityFunction arg1, DensityFunction arg2) {
        double min1 = arg1.minValue();
        double min2 = arg2.minValue();
        double max1 = arg1.maxValue();
        double max2 = arg2.maxValue();
        double min = switch (type) {
            case ADD -> min1 + min2;
            case MUL -> mulMin(min1, min2, max1, max2);
            case MIN -> Math.min(min1, min2);
            case MAX -> Math.max(min1, min2);
        };
        double max = switch (type) {
            case ADD -> max1 + max2;
            case MUL -> mulMax(min1, min2, max1, max2);
            case MIN -> Math.min(max1, max2);
            case MAX -> Math.max(max1, max2);
        };
        return new Ap2(type, arg1, arg2, min, max);
    }

    /** MC MUL min: if both positive -> min1*min2; both negative -> max1*max2;
     *  else min(min1*max2, max1*min2). */
    static double mulMin(double min1, double min2, double max1, double max2) {
        if (min1 > 0 && min2 > 0) {
            return min1 * min2;
        }
        if (max1 < 0 && max2 < 0) {
            return max1 * max2;
        }
        return Math.min(min1 * max2, max1 * min2);
    }

    /** MC MUL max: if both positive -> max1*max2; both negative -> min1*min2;
     *  else max(min1*min2, max1*max2). */
    static double mulMax(double min1, double min2, double max1, double max2) {
        if (min1 > 0 && min2 > 0) {
            return max1 * max2;
        }
        if (max1 < 0 && max2 < 0) {
            return min1 * min2;
        }
        return Math.max(min1 * min2, max1 * max2);
    }

    Type type();

    DensityFunction argument1();

    DensityFunction argument2();
}
