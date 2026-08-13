package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;
import team.visceral.organellium.engine.func.Mth;

/**
 * Port of MC's {@code DensityFunctions.Mapped} (1.21.1) — unary transforms
 * (abs/square/cube/halfNegative/quarterNegative/squeeze).
 *
 * <p>Verified against bytecode 2026-08-12:</p>
 * <ul>
 *   <li>{@code create}: bounds from {@code transform} of input bounds; for
 *       ABS/SQUARE the min is {@code max(0, input.min)} (never negative)</li>
 *   <li>{@code transform}: ABS=abs; SQUARE=d*d; CUBE=d^3;
 *       HALF_NEGATIVE=d>0?d:d*0.5; QUARTER_NEGATIVE=d>0?d:d*0.25;
 *       SQUEEZE=clamp(d,-1,1)/2 - clamp^3/24</li>
 * </ul>
 */
// [DELTA] — F8.1: Mapped del AST de DFs.
public final class Mapped implements PureTransformer {

    public enum Type {
        ABS, SQUARE, CUBE, HALF_NEGATIVE, QUARTER_NEGATIVE, SQUEEZE
    }

    private final Type type;
    private final DensityFunction input;
    private final double minValue;
    private final double maxValue;

    private Mapped(Type type, DensityFunction input, double minValue, double maxValue) {
        this.type = type;
        this.input = input;
        this.minValue = minValue;
        this.maxValue = maxValue;
    }

    public static Mapped create(Type type, DensityFunction input) {
        double min = input.minValue();
        double minT = transform(type, min);
        double maxT = transform(type, input.maxValue());
        if (type != Type.ABS && type != Type.SQUARE) {
            return new Mapped(type, input, minT, maxT);
        }
        return new Mapped(type, input, Math.max(0, min), Math.max(minT, maxT));
    }

    private static double transform(Type type, double value) {
        return switch (type) {
            case ABS -> Math.abs(value);
            case SQUARE -> value * value;
            case CUBE -> value * value * value;
            case HALF_NEGATIVE -> value > 0.0 ? value : value * 0.5;
            case QUARTER_NEGATIVE -> value > 0.0 ? value : value * 0.25;
            case SQUEEZE -> {
                double d = Mth.clamp(value, -1.0, 1.0);
                yield d / 2.0 - d * d * d / 24.0;
            }
        };
    }

    @Override
    public double transform(double value) {
        return transform(type, value);
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        return create(type, input.mapAll(visitor));
    }

    public Type type() {
        return type;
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
