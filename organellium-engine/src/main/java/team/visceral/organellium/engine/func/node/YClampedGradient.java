package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;
import team.visceral.organellium.engine.func.Mth;

/**
 * Port of MC's {@code DensityFunctions.YClampedGradient} (1.21.1) — a Y-only
 * gradient clamped between fromY and toY. Verified against bytecode 2026-08-12:
 * compute = Mth.clampedMap(blockY, fromY, toY, fromValue, toValue);
 * bounds = min/max(fromValue, toValue).
 */
// [DELTA] — F8.1: YClampedGradient del AST de DFs.
public final class YClampedGradient implements DensityFunction.SimpleFunction {

    private final int fromY;
    private final int toY;
    private final double fromValue;
    private final double toValue;

    public YClampedGradient(int fromY, int toY, double fromValue, double toValue) {
        this.fromY = fromY;
        this.toY = toY;
        this.fromValue = fromValue;
        this.toValue = toValue;
    }

    @Override
    public double compute(FunctionContext context) {
        return Mth.clampedMap(context.blockY(), fromY, toY, fromValue, toValue);
    }

    @Override
    public double minValue() {
        return Math.min(fromValue, toValue);
    }

    @Override
    public double maxValue() {
        return Math.max(fromValue, toValue);
    }

    public int fromY() {
        return fromY;
    }

    public int toY() {
        return toY;
    }

    public double fromValue() {
        return fromValue;
    }

    public double toValue() {
        return toValue;
    }
}
