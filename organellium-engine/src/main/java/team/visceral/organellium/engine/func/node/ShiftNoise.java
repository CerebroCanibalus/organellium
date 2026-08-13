package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * Port of MC's {@code DensityFunctions.ShiftNoise} (1.21.1) — a noise sampled
 * as a displacement. Verified against bytecode 2026-08-12:
 * {@code compute(x,y,z) = offsetNoise.getValue(x*0.25, y*0.25, z*0.25) * 4.0}
 * (the quarter-scale offset noise amplified x4).
 */
// [DELTA] — F8.1: ShiftNoise del AST de DFs.
public interface ShiftNoise extends DensityFunction {

    NoiseHolder offsetNoise();

    @Override
    default double minValue() {
        return -offsetNoise().maxValue();
    }

    @Override
    default double maxValue() {
        return offsetNoise().maxValue();
    }

    /** MC {@code compute(double,double,double)} — quarter-scale + x4. */
    default double compute(double x, double y, double z) {
        return offsetNoise().getValue(x * 0.25, y * 0.25, z * 0.25) * 4.0;
    }

    @Override
    default void fillArray(double[] array, ContextProvider provider) {
        provider.fillAllDirectly(array, this);
    }
}
