package team.visceral.organellium.impl.bridge.dfc;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * F8.4.D.1: Mutable context for DFC fillArray optimization.
 * Reuses a single instance across all points in fillArray to avoid
 * creating a new SinglePointContext per point.
 */
// [DELTA] — F8.4.D.1: contexto mutable para optimizar fillArray del DFC.
public final class MutableFunctionContext implements DensityFunction.FunctionContext {
    private int blockX;
    private int blockY;
    private int blockZ;

    public void set(int x, int y, int z) {
        this.blockX = x;
        this.blockY = y;
        this.blockZ = z;
    }

    @Override
    public int blockX() {
        return blockX;
    }

    @Override
    public int blockY() {
        return blockY;
    }

    @Override
    public int blockZ() {
        return blockZ;
    }
}
