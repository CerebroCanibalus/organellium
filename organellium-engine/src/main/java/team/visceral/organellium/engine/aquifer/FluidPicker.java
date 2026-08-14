package team.visceral.organellium.engine.aquifer;

/**
 * MC {@code Aquifer.FluidPicker} — the global fluid source for a dimension.
 * The vanilla overworld picker returns lava below -54, water below sea level
 * (63), air above. Ported from the {@code NoiseBasedChunkGenerator}
 * {@code createFluidPicker} lambda (1.21.1).
 */
// [DELTA] — F8.1-bis: picker de fluidos del motor funcional.
public interface FluidPicker {

    FluidStatus computeFluid(int x, int y, int z);

    /** MC {@code createFluidPicker}: lava under min(-54, seaLevel), default
     *  fluid under sea level, air otherwise. */
    static FluidPicker vanilla(int seaLevel, FluidKind defaultFluid) {
        return (x, y, z) -> y < Math.min(-54, seaLevel)
            ? new FluidStatus(-54, FluidKind.LAVA)
            : new FluidStatus(seaLevel, defaultFluid);
    }
}
