package team.visceral.organellium.impl.server.bridge;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.engine.aquifer.Aquifer;
import team.visceral.organellium.engine.aquifer.FluidKind;
import team.visceral.organellium.engine.aquifer.FluidPicker;
import team.visceral.organellium.engine.func.DensityFunction;
import team.visceral.organellium.engine.func.DensityFunctions;
import team.visceral.organellium.engine.noise.NoiseChunk;
import team.visceral.organellium.engine.noise.NoiseSettings;
import team.visceral.organellium.engine.random.PositionalRandomFactory;
import team.visceral.organellium.engine.router.NoiseRouter;

/**
 * F8.3b — fills a real {@link ChunkAccess} with the pure Organellium Engine,
 * replicating vanilla's {@code NoiseBasedChunkGenerator.doFill} (the NOISE
 * ChunkStatus step) block-for-block.
 *
 * <p>The algorithm is the exact MC 1.21.1 loop: for each X cell advance, each
 * Z cell, Y cells descending, run the interpolated density (the engine
 * {@link NoiseChunk} IS the {@code FunctionContext} — {@code getInterpolatedState}
 * equivalent) and the engine aquifer's substance. The engine produces
 * {@link FluidKind} (null = solid), which the bridge maps to a real
 * {@code BlockState}: {@code null → settings.defaultBlock()},
 * {@code WATER/LAVA → Blocks.*}, {@code AIR → AIR}.</p>
 *
 * <p>This is the doFill path of Fase 8.3 integration: when
 * {@code EngineConfig.fillEnabled()} is true (OPT-IN, default false), the
 * {@code NoiseBasedChunkGeneratorMixin} diverts the vanilla fill to this
 * engine path. Parity was validated by {@code EngineParityGameTest} on the
 * overworld (96/96), nether (32/32) and end (32/32).</p>
 */
// [DELTA] — F8.3b: doFill del engine (integración ChunkStatus, OPT-IN).
public final class EngineChunkFiller {

    private static final Logger LOGGER = LoggerFactory.getLogger("EngineChunkFiller");

    private EngineChunkFiller() {
    }

    /**
     * Fills the chunk using the engine worldgen (density + aquifer). Returns
     * the same chunk (vanilla's {@code doFill} returns it too).
     *
     * <p>The {@code aquiferRandom} is {@code RandomState.aquiferRandom()} —
     * the exact {@code PositionalRandomFactory} vanilla uses for its aquifer,
     * so the engine consumes the same RNG chain and the resulting fluids are
     * seed-exact.</p>
     */
    public static ChunkAccess fill(ChunkAccess chunk, RandomState randomState,
                                   NoiseGeneratorSettings settings,
                                   PositionalRandomFactory aquiferRandom) {
        NoiseSettings engineSettings = NoiseSettings.create(
            settings.noiseSettings().minY(), settings.noiseSettings().height(), 1, 2);
        ChunkPos chunkPos = chunk.getPos();
        int minBlockX = chunkPos.getMinBlockX();
        int minBlockZ = chunkPos.getMinBlockZ();

        NoiseRouter engineRouter = EngineRouterAdapter.fromVanilla(randomState.router());
        FluidPicker enginePicker = FluidPicker.vanilla(settings.seaLevel(),
            FluidKindMapper.fromBlockState(settings.defaultFluid()));
        PositionalRandomFactory engineRandom = aquiferRandom;

        NoiseChunk engineChunk = NoiseChunk.forChunk(
            engineSettings, minBlockX, minBlockZ,
            DensityFunctions.BeardifierMarker.INSTANCE);

        // The engine chunk needs the router's initial density before wrapping
        // (preliminarySurfaceLevel / some caches call it).
        engineChunk.setInitialDensityNoJaggedness(engineRouter.initialDensityWithoutJaggedness());

        // Wrap the router's density functions with the chunk's interpolators
        // (MC: noiserouter.mapAll(this::wrap)) — the engine marker system
        // produces the NoiseInterpolator/caches per function.
        NoiseRouter wrappedRouter = engineRouter.mapAll(engineChunk::wrap);

        // The density fed to the aquifer: cacheAllInCell(add(finalDensity, beardifier))
        // wrapped by the chunk (MC: getInterpolatedState's blockStateRule).
        DensityFunction density = engineChunk.wrap(DensityFunctions.cacheAllInCell(
            DensityFunctions.add(wrappedRouter.finalDensity(),
                DensityFunctions.BeardifierMarker.INSTANCE)));

        Aquifer engineAquifer = Aquifer.create(
            engineChunk, minBlockX, minBlockZ, wrappedRouter, engineRandom,
            engineSettings.minY(), engineSettings.height(), enginePicker);

        Heightmap oceanFloor = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG);
        Heightmap worldSurface = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);

        int cellWidth = engineChunk.cellWidth();
        int cellHeight = engineChunk.cellHeight();
        int cellCountXZ = engineChunk.cellCountXZ(); // 16/cellWidth
        int cellCountY = engineChunk.cellCountY();
        int cellNoiseMinY = engineChunk.cellNoiseMinY();

        BlockPos.MutableBlockPos mutable = new BlockPos.MutableBlockPos();

        engineChunk.initializeForFirstCellX();

        for (int cellX = 0; cellX < cellCountXZ; cellX++) {
            engineChunk.advanceCellX(cellX);

            for (int cellZ = 0; cellZ < cellCountXZ; cellZ++) {
                int sectionIndex = chunk.getSectionsCount() - 1;
                net.minecraft.world.level.chunk.LevelChunkSection section = chunk.getSection(sectionIndex);

                for (int cellY = cellCountY - 1; cellY >= 0; cellY--) {
                    engineChunk.selectCellYZ(cellY, cellZ);

                    for (int inCellY = cellHeight - 1; inCellY >= 0; inCellY--) {
                        int blockY = (cellNoiseMinY + cellY) * cellHeight + inCellY;
                        int sectionY = blockY & 15;
                        int newSectionIndex = chunk.getSectionIndex(blockY);
                        if (sectionIndex != newSectionIndex) {
                            sectionIndex = newSectionIndex;
                            section = chunk.getSection(newSectionIndex);
                        }

                        double deltaY = (double) inCellY / cellHeight;
                        engineChunk.updateForY(blockY, deltaY);

                        for (int inCellX = 0; inCellX < cellWidth; inCellX++) {
                            int blockX = minBlockX + cellX * cellWidth + inCellX;
                            int sectionX = blockX & 15;
                            double deltaX = (double) inCellX / cellWidth;
                            engineChunk.updateForX(blockX, deltaX);

                            for (int inCellZ = 0; inCellZ < cellWidth; inCellZ++) {
                                int blockZ = minBlockZ + cellZ * cellWidth + inCellZ;
                                int sectionZ = blockZ & 15;
                                double deltaZ = (double) inCellZ / cellWidth;
                                engineChunk.updateForZ(blockZ, deltaZ);

                                // getInterpolatedState(): the chunk IS the context.
                                double densityValue = density.compute(engineChunk);
                                FluidKind kind = engineAquifer.computeSubstance(engineChunk, densityValue);
                                BlockState state = FluidKindMapper.toBlockState(kind);
                                if (state == null) {
                                    state = settings.defaultBlock();
                                }

                                if (state != net.minecraft.world.level.block.Blocks.AIR.defaultBlockState()) {
                                    section.setBlockState(sectionX, sectionY, sectionZ, state, false);
                                    oceanFloor.update(sectionX, blockY, sectionZ, state);
                                    worldSurface.update(sectionX, blockY, sectionZ, state);
                                    if (engineAquifer.shouldScheduleFluidUpdate() && !state.getFluidState().isEmpty()) {
                                        mutable.set(blockX, blockY, blockZ);
                                        chunk.markPosForPostprocessing(mutable);
                                    }
                                }
                            }
                        }
                    }
                }
            }

            engineChunk.swapSlices();
        }

        engineChunk.stopInterpolation();
        return chunk;
    }
}
