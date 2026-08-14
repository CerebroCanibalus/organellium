package team.visceral.organellium.impl.server.bridge;

import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;

/**
 * Builds the engine's pure {@link team.visceral.organellium.engine.router.NoiseRouter}
 * from the REAL vanilla router (F8.3a puente de paridad).
 *
 * <p>INNOVACIÓN: the vanilla router (composed by {@code NoiseRouterData},
 * 600+ lines of DFs) is NOT ported — the bridge wraps each of the 15 real
 * DFs in a {@link MinecraftDensityFunctionAdapter}. The engine then consumes
 * the exact same functions vanilla uses, so parity is meaningful.</p>
 */
// [DELTA] — F8.3a: adaptador del router real de MC al engine.
public final class EngineRouterAdapter {

    private EngineRouterAdapter() {
    }

    /** Wraps {@code RandomState.router()} into an engine NoiseRouter. */
    public static team.visceral.organellium.engine.router.NoiseRouter fromRandomState(RandomState randomState) {
        return fromVanilla(randomState.router());
    }

    /** Wraps a vanilla {@link NoiseRouter} (15 DFs) into the engine record. */
    public static team.visceral.organellium.engine.router.NoiseRouter fromVanilla(NoiseRouter vanilla) {
        return new team.visceral.organellium.engine.router.NoiseRouter(
            wrap(vanilla.barrierNoise()),
            wrap(vanilla.fluidLevelFloodednessNoise()),
            wrap(vanilla.fluidLevelSpreadNoise()),
            wrap(vanilla.lavaNoise()),
            wrap(vanilla.temperature()),
            wrap(vanilla.vegetation()),
            wrap(vanilla.continents()),
            wrap(vanilla.erosion()),
            wrap(vanilla.depth()),
            wrap(vanilla.ridges()),
            wrap(vanilla.initialDensityWithoutJaggedness()),
            wrap(vanilla.finalDensity()),
            wrap(vanilla.veinToggle()),
            wrap(vanilla.veinRidged()),
            wrap(vanilla.veinGap())
        );
    }

    private static team.visceral.organellium.engine.func.DensityFunction wrap(DensityFunction df) {
        return new MinecraftDensityFunctionAdapter(df);
    }
}
