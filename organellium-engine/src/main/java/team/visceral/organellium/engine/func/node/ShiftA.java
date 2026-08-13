package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * Port of MC's {@code DensityFunctions.ShiftA} (1.21.1) — the shift_y offset
 * noise (2D: y pinned to 0). Verified against bytecode 2026-08-12:
 * {@code compute(ctx) = compute(blockX, 0.0, blockZ)}.
 */
// [DELTA] — F8.1: ShiftA del AST de DFs.
public final class ShiftA implements ShiftNoise {

    private final NoiseHolder offsetNoise;

    public ShiftA(NoiseHolder offsetNoise) {
        this.offsetNoise = offsetNoise;
    }

    @Override
    public double compute(FunctionContext context) {
        return compute(context.blockX(), 0.0, context.blockZ());
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        return new ShiftA(visitor.visitNoise(offsetNoise));
    }

    @Override
    public NoiseHolder offsetNoise() {
        return offsetNoise;
    }
}
