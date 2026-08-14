package team.visceral.organellium.engine.aquifer;

import java.util.Arrays;
import team.visceral.organellium.engine.func.DensityFunction;
import team.visceral.organellium.engine.func.DimensionConstants;
import team.visceral.organellium.engine.func.Mth;
import team.visceral.organellium.engine.noise.BlockPosUtil;
import team.visceral.organellium.engine.noise.NoiseChunk;
import team.visceral.organellium.engine.random.PositionalRandomFactory;
import team.visceral.organellium.engine.router.NoiseRouter;

/**
 * Port of MC's {@code Aquifer} interface (1.21.1) — the pure functional
 * fluid decision for a chunk. INNOVACIÓN F8.1-bis: {@code computeSubstance}
 * returns {@link FluidKind} instead of {@code BlockState} (the engine is
 * MC-free; the NeoForge bridge maps to {@code Blocks.*}).
 */
// [DELTA] — F8.1-bis: interfaz de acuífero del motor funcional.
public interface Aquifer {

    static Aquifer create(
        NoiseChunk noiseChunk,
        int chunkMinBlockX,
        int chunkMinBlockZ,
        NoiseRouter router,
        PositionalRandomFactory randomFactory,
        int minY,
        int height,
        FluidPicker globalFluidPicker
    ) {
        return new NoiseBasedAquifer(noiseChunk, chunkMinBlockX, chunkMinBlockZ, router, randomFactory, minY, height, globalFluidPicker);
    }

    static Aquifer createDisabled(FluidPicker globalFluidPicker) {
        return new Aquifer() {
            @Override
            public FluidKind computeSubstance(DensityFunction.FunctionContext context, double density) {
                return density > 0.0 ? null : globalFluidPicker.computeFluid(context.blockX(), context.blockY(), context.blockZ()).at(context.blockY());
            }

            @Override
            public boolean shouldScheduleFluidUpdate() {
                return false;
            }
        };
    }

    /** MC {@code OverworldBiomeBuilder.isDeepDarkRegion} — 1-line static,
     *  verified against bytecode 2026-08-13 (no full builder port needed). */
    static boolean isDeepDarkRegion(DensityFunction erosion, DensityFunction depth, DensityFunction.FunctionContext context) {
        return erosion.compute(context) < -0.225 && depth.compute(context) > 0.9;
    }

    /**
     * The fluid (or {@code null} if the block stays solid) at a point.
     *
     * @param density the final density at the point (density > 0 = solid)
     */
    FluidKind computeSubstance(DensityFunction.FunctionContext context, double density);

    boolean shouldScheduleFluidUpdate();
}
