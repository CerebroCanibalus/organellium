package team.visceral.organellium.engine.biome;

import team.visceral.organellium.engine.func.DensityFunction;

import java.util.List;

/**
 * Port of MC's {@code Climate.Sampler} (1.21.1) — evaluates the 6 climate
 * density functions at a position and quantizes them into a
 * {@link TargetPoint}. Verified against bytecode 2026-08-12:
 * {@code sample(x,y,z)} converts the quart coords to blocks (x*4) and
 * {@code Climate.target(...)} quantizes the 6 float results.
 */
// [DELTA] — F8.1: ClimateSampler de Climate portado.
public record ClimateSampler(DensityFunction temperature, DensityFunction humidity,
                             DensityFunction continentalness, DensityFunction erosion,
                             DensityFunction depth, DensityFunction weirdness,
                             List<ParameterPoint> spawnTarget) {

    /** MC {@code QuartPos.toBlock} — quart to block (×4). */
    public static int quartToBlock(int quartPos) {
        return quartPos * 4;
    }

    /** MC {@code sample(x,y,z)} — x/y/z are QUART positions. */
    public TargetPoint sample(int x, int y, int z) {
        int bx = quartToBlock(x);
        int by = quartToBlock(y);
        int bz = quartToBlock(z);
        DensityFunction.FunctionContext context = new DensityFunction.SinglePointContext(bx, by, bz);
        return Climate.target(
                (float) temperature.compute(context),
                (float) humidity.compute(context),
                (float) continentalness.compute(context),
                (float) erosion.compute(context),
                (float) depth.compute(context),
                (float) weirdness.compute(context));
    }
}
