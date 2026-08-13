package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * Port of MC's {@code DensityFunctions.ShiftB} (1.21.1) — the shift_z offset
 * noise (rotated: z, x, y-pinned). Verified against bytecode 2026-08-12:
 * {@code compute(ctx) = compute(blockZ, blockX, 0.0)}.
 */
// [DELTA] — F8.1: ShiftB del AST de DFs.
public final class ShiftB implements ShiftNoise {

    private final NoiseHolder offsetNoise;

    public ShiftB(NoiseHolder offsetNoise) {
        this.offsetNoise = offsetNoise;
    }

    @Override
    public double compute(FunctionContext context) {
        return compute(context.blockZ(), context.blockX(), 0.0);
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        return new ShiftB(visitor.visitNoise(offsetNoise));
    }

    @Override
    public NoiseHolder offsetNoise() {
        return offsetNoise;
    }
}
