package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * Port of MC's {@code DensityFunctions.Noise} (1.21.1) — a NormalNoise sample
 * scaled per axis.
 *
 * <p>Verified against bytecode 2026-08-12:</p>
 * <ul>
 *   <li>constructor {@code (holder, xzScale, yScale)} leaves min/max at 0
 *       (the factory wraps with {@code mapFromUnitTo} for real bounds)</li>
 *   <li>{@code compute = noise.getValue(blockX*xzScale, blockY*yScale,
 *       blockZ*xzScale)}</li>
 *   <li>fillArray = provider.fillAllDirectly (context-dependent)</li>
 * </ul>
 */
// [DELTA] — F8.1: Noise del AST de DFs.
public final class Noise implements DensityFunction {

    private final NoiseHolder noise;
    private final double xzScale;
    private final double yScale;
    private final double minValue;
    private final double maxValue;

    public Noise(NoiseHolder noise, double xzScale, double yScale) {
        this(noise, xzScale, yScale, 0.0, 0.0);
    }

    public Noise(NoiseHolder noise, double xzScale, double yScale, double minValue, double maxValue) {
        this.noise = noise;
        this.xzScale = xzScale;
        this.yScale = yScale;
        this.minValue = minValue;
        this.maxValue = maxValue;
    }

    @Override
    public double compute(FunctionContext context) {
        return noise.getValue(context.blockX() * xzScale, context.blockY() * yScale, context.blockZ() * xzScale);
    }

    @Override
    public void fillArray(double[] array, ContextProvider provider) {
        provider.fillAllDirectly(array, this);
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        return new Noise(visitor.visitNoise(noise), xzScale, yScale, minValue, maxValue);
    }

    @Override
    public double minValue() {
        return minValue;
    }

    @Override
    public double maxValue() {
        return maxValue;
    }

    public NoiseHolder noise() {
        return noise;
    }

    public double xzScale() {
        return xzScale;
    }

    public double yScale() {
        return yScale;
    }
}
