package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

import java.util.Arrays;

/**
 * Port of MC's {@code DensityFunctions.Constant} (1.21.1) — a constant value.
 * Verified against bytecode 2026-08-12: compute = value; fillArray fills;
 * min/max = value; ZERO singleton.
 */
// [DELTA] — F8.1: nodo Constant del AST de DFs.
public final class Constant implements DensityFunction.SimpleFunction {

    public static final Constant ZERO = new Constant(0.0);

    private final double value;

    public Constant(double value) {
        this.value = value;
    }

    @Override
    public double compute(FunctionContext context) {
        return value;
    }

    @Override
    public void fillArray(double[] array, ContextProvider provider) {
        Arrays.fill(array, value);
    }

    @Override
    public double minValue() {
        return value;
    }

    @Override
    public double maxValue() {
        return value;
    }

    public double value() {
        return value;
    }

    @Override
    public String toString() {
        return "Constant[" + value + "]";
    }
}
