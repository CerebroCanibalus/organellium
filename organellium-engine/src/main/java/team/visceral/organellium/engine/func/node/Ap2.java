package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * Port of MC's {@code DensityFunctions.Ap2} (1.21.1) — the concrete binary
 * node. Verified against bytecode 2026-08-12: compute applies the type op to
 * the two arguments; bounds come from {@link TwoArgumentSimpleFunction#create}.
 */
// [DELTA] — F8.1: Ap2 del AST de DFs.
public final class Ap2 implements TwoArgumentSimpleFunction {

    private final Type type;
    private final DensityFunction argument1;
    private final DensityFunction argument2;
    private final double minValue;
    private final double maxValue;

    Ap2(Type type, DensityFunction argument1, DensityFunction argument2, double minValue, double maxValue) {
        this.type = type;
        this.argument1 = argument1;
        this.argument2 = argument2;
        this.minValue = minValue;
        this.maxValue = maxValue;
    }

    @Override
    public double compute(FunctionContext context) {
        double a = argument1.compute(context);
        double b = argument2.compute(context);
        return switch (type) {
            case ADD -> a + b;
            case MUL -> a * b;
            case MIN -> Math.min(a, b);
            case MAX -> Math.max(a, b);
        };
    }

    @Override
    public void fillArray(double[] array, ContextProvider provider) {
        double[] a = new double[array.length];
        double[] b = new double[array.length];
        argument1.fillArray(a, provider);
        argument2.fillArray(b, provider);
        for (int i = 0; i < array.length; i++) {
            array[i] = switch (type) {
                case ADD -> a[i] + b[i];
                case MUL -> a[i] * b[i];
                case MIN -> Math.min(a[i], b[i]);
                case MAX -> Math.max(a[i], b[i]);
            };
        }
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        return TwoArgumentSimpleFunction.create(type, argument1.mapAll(visitor), argument2.mapAll(visitor));
    }

    @Override
    public Type type() {
        return type;
    }

    @Override
    public DensityFunction argument1() {
        return argument1;
    }

    @Override
    public DensityFunction argument2() {
        return argument2;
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
