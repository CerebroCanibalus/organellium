package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * Port of MC's {@code DensityFunctions.MulOrAdd} (1.21.1) — a binary op where
 * one argument is a constant (used by the codec path; the factory always
 * creates {@link Ap2} for add/mul). Verified against bytecode 2026-08-12:
 * transform = input * arg (MUL) or input + arg (ADD).
 */
// [DELTA] — F8.1: MulOrAdd del AST de DFs (completitud codec).
public final class MulOrAdd implements PureTransformer {

    public enum Type {
        MUL, ADD
    }

    private final Type specificType;
    private final DensityFunction input;
    private final double minValue;
    private final double maxValue;
    private final double argument;

    public MulOrAdd(Type specificType, DensityFunction input, double minValue, double maxValue, double argument) {
        this.specificType = specificType;
        this.input = input;
        this.minValue = minValue;
        this.maxValue = maxValue;
        this.argument = argument;
    }

    @Override
    public double transform(double value) {
        return specificType == Type.MUL ? value * argument : value + argument;
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        return new MulOrAdd(specificType, input.mapAll(visitor), minValue, maxValue, argument);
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

    public Type specificType() {
        return specificType;
    }

    public double argument() {
        return argument;
    }
}
