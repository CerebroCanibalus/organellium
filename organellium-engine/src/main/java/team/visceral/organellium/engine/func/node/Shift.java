package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * Port of MC's {@code DensityFunctions.Shift} (1.21.1) — the shift_x offset
 * noise. Verified against bytecode 2026-08-12:
 * {@code compute(ctx) = compute(blockX, blockY, blockZ)}.
 */
// [DELTA] — F8.1: Shift del AST de DFs.
public final class Shift implements ShiftNoise {

    private final NoiseHolder offsetNoise;

    public Shift(NoiseHolder offsetNoise) {
        this.offsetNoise = offsetNoise;
    }

    @Override
    public double compute(FunctionContext context) {
        return compute(context.blockX(), context.blockY(), context.blockZ());
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        return new Shift(visitor.visitNoise(offsetNoise));
    }

    @Override
    public NoiseHolder offsetNoise() {
        return offsetNoise;
    }
}
