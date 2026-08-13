package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * Port of MC's {@code DensityFunctions.ShiftedNoise} (1.21.1) — a NormalNoise
 * sampled at a position displaced by three shift functions.
 *
 * <p>Verified against bytecode 2026-08-12:
 * {@code getValue(x*xzScale + shiftX.compute(ctx),
 * y*yScale + shiftY.compute(ctx), z*xzScale + shiftZ.compute(ctx))};
 * bounds = ±noise.maxValue() (the shift only moves the sample point).</p>
 */
// [DELTA] — F8.1: ShiftedNoise del AST de DFs.
public final class ShiftedNoise implements DensityFunction {

    private final DensityFunction shiftX;
    private final DensityFunction shiftY;
    private final DensityFunction shiftZ;
    private final double xzScale;
    private final double yScale;
    private final NoiseHolder noise;

    public ShiftedNoise(DensityFunction shiftX, DensityFunction shiftY, DensityFunction shiftZ,
                        double xzScale, double yScale, NoiseHolder noise) {
        this.shiftX = shiftX;
        this.shiftY = shiftY;
        this.shiftZ = shiftZ;
        this.xzScale = xzScale;
        this.yScale = yScale;
        this.noise = noise;
    }

    @Override
    public double compute(FunctionContext context) {
        double x = context.blockX() * xzScale + shiftX.compute(context);
        double y = context.blockY() * yScale + shiftY.compute(context);
        double z = context.blockZ() * xzScale + shiftZ.compute(context);
        return noise.getValue(x, y, z);
    }

    @Override
    public void fillArray(double[] array, ContextProvider provider) {
        provider.fillAllDirectly(array, this);
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        return new ShiftedNoise(shiftX.mapAll(visitor), shiftY.mapAll(visitor), shiftZ.mapAll(visitor),
                xzScale, yScale, visitor.visitNoise(noise));
    }

    @Override
    public double minValue() {
        return -noise.maxValue();
    }

    @Override
    public double maxValue() {
        return noise.maxValue();
    }

    public DensityFunction shiftX() {
        return shiftX;
    }

    public DensityFunction shiftY() {
        return shiftY;
    }

    public DensityFunction shiftZ() {
        return shiftZ;
    }

    public double xzScale() {
        return xzScale;
    }

    public double yScale() {
        return yScale;
    }

    public NoiseHolder noise() {
        return noise;
    }
}
