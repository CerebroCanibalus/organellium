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

    /** Timing accumulators (reset every N fills, logged by the mixin). */
    static long totalRouterNs, totalAquiferInitNs, totalLoopNs,
                totalDensityNs, totalAquiferNs, totalFills;
    /** F8.4 DEBUG: granular inner-loop timing breakdown. */
    static long totalInterpNs, totalHeightmapNs, totalBlockSetNs, totalSectionNs;
    /** F8.4.D.1 DEEP DEBUG: measure "other" breakdown. */
    static long totalUpdateYNs, totalUpdateXNs, totalUpdateZNs, totalSelectCellNs, 
                totalAdvanceCellNs, totalSwapSlicesNs, totalComputeCallNs;
    private static final int TIMING_LOG_INTERVAL = 200;

    private EngineChunkFiller() {
    }

    /** Called by the mixin every TIMING_LOG_INTERVAL fills to dump accumulated timing. */
    public static void logTimingAndReset() {
        if (totalFills == 0) return;
        double router = totalRouterNs / 1e6 / totalFills;
        double aquiferInit = totalAquiferInitNs / 1e6 / totalFills;
        double loop = totalLoopNs / 1e6 / totalFills;
        double density = totalDensityNs / 1e6 / totalFills;
        double aquifer = totalAquiferNs / 1e6 / totalFills;
        double interp = totalInterpNs / 1e6 / totalFills;
        double heightmap = totalHeightmapNs / 1e6 / totalFills;
        double blockSet = totalBlockSetNs / 1e6 / totalFills;
        double sectionLookup = totalSectionNs / 1e6 / totalFills;
        double other = loop - density - aquifer - interp - heightmap - blockSet - sectionLookup;
        
        // F8.4.D.1 DEEP DEBUG: "other" breakdown
        double updateY = totalUpdateYNs / 1e6 / totalFills;
        double updateX = totalUpdateXNs / 1e6 / totalFills;
        double updateZ = totalUpdateZNs / 1e6 / totalFills;
        double selectCell = totalSelectCellNs / 1e6 / totalFills;
        double advanceCell = totalAdvanceCellNs / 1e6 / totalFills;
        double swapSlices = totalSwapSlicesNs / 1e6 / totalFills;
        double computeCall = totalComputeCallNs / 1e6 / totalFills;
        double loopOverhead = other - updateY - updateX - updateZ - selectCell - advanceCell - swapSlices - computeCall;
        
        // F8.4.D.1 DEEP DEBUG: selectCellYZ breakdown
        double selectCellInterp = NoiseChunk.selectCellInterpolatorNs / 1e6 / totalFills;
        double selectCellFill = NoiseChunk.selectCellFillArrayNs / 1e6 / totalFills;
        
        // F8.4.D.1 DEEP DEBUG: fillAllDirectly breakdown
        double fillTotal = NoiseChunk.fillAllDirectlyTotalNs / 1e6 / totalFills;
        double fillCompute = NoiseChunk.fillAllDirectlyComputeNs / 1e6 / totalFills;
        double fillOverhead = NoiseChunk.fillAllDirectlyOverheadNs / 1e6 / totalFills;
        long fillCalls = NoiseChunk.fillAllDirectlyCalls / totalFills;
        long fillCount = NoiseChunk.fillAllDirectlyCount / totalFills;
        
        // F8.4.D.1 DEEP DEBUG: Ap2.fillArray breakdown
        double ap2Total = team.visceral.organellium.engine.func.node.Ap2.ap2FillArrayTotalNs / 1e6 / totalFills;
        double ap2Alloc = team.visceral.organellium.engine.func.node.Ap2.ap2FillArrayAllocNs / 1e6 / totalFills;
        double ap2Arg1 = team.visceral.organellium.engine.func.node.Ap2.ap2FillArrayArg1Ns / 1e6 / totalFills;
        double ap2Arg2 = team.visceral.organellium.engine.func.node.Ap2.ap2FillArrayArg2Ns / 1e6 / totalFills;
        double ap2Combine = team.visceral.organellium.engine.func.node.Ap2.ap2FillArrayCombineNs / 1e6 / totalFills;
        long ap2Calls = team.visceral.organellium.engine.func.node.Ap2.ap2FillArrayCalls / totalFills;
        
        LOGGER.info(String.format(
            "[EngineFill] %d fills | router=%.1fms aquiferInit=%.1fms loop=%.1fms | " +
            "density=%.1fms aquifer=%.1fms interp=%.1fms heightmap=%.1fms blockSet=%.1fms section=%.1fms other=%.1fms | " +
            "adapterComputes=%d%n" +
            "[EngineFill] 'other' breakdown: updateY=%.1fms updateX=%.1fms updateZ=%.1fms " +
            "selectCell=%.1fms advanceCell=%.1fms swapSlices=%.1fms computeCall=%.1fms loopOverhead=%.1fms%n" +
            "[EngineFill] selectCellYZ breakdown: interpolators=%.1fms fillArray=%.1fms%n" +
            "[EngineFill] fillAllDirectly: calls=%d count=%d total=%.1fms compute=%.1fms overhead=%.1fms%n" +
            "[EngineFill] Ap2.fillArray: calls=%d total=%.1fms alloc=%.1fms arg1=%.1fms arg2=%.1fms combine=%.1fms",
            totalFills, router, aquiferInit, loop,
            density, aquifer, interp, heightmap, blockSet, sectionLookup, other,
            MinecraftDensityFunctionAdapter.computeCount / Math.max(totalFills, 1),
            updateY, updateX, updateZ, selectCell, advanceCell, swapSlices, computeCall, loopOverhead,
            selectCellInterp, selectCellFill,
            fillCalls, fillCount, fillTotal, fillCompute, fillOverhead,
            ap2Calls, ap2Total, ap2Alloc, ap2Arg1, ap2Arg2, ap2Combine));
        totalRouterNs = totalAquiferInitNs = totalLoopNs = totalDensityNs = totalAquiferNs = 0;
        totalInterpNs = totalHeightmapNs = totalBlockSetNs = totalSectionNs = 0;
        totalUpdateYNs = totalUpdateXNs = totalUpdateZNs = totalSelectCellNs = 0;
        totalAdvanceCellNs = totalSwapSlicesNs = totalComputeCallNs = 0;
        totalFills = 0;
        MinecraftDensityFunctionAdapter.computeCount = 0;
        // F8.4.D.1: dump the per-DF profiler table (if enabled) right after the
        // timing breakdown so the bottleneck is named, not just a number.
        team.visceral.organellium.impl.bridge.dfc.DfProfiler.dumpAndReset();
        // F8.4.D.6: dump timeline of outlier events (calls > 2ms) so we can see WHEN they happened.
        team.visceral.organellium.impl.bridge.dfc.TimelineLogger.dumpAndReset();
        NoiseChunk.selectCellInterpolatorNs = 0;
        NoiseChunk.selectCellFillArrayNs = 0;
        NoiseChunk.fillAllDirectlyTotalNs = 0;
        NoiseChunk.fillAllDirectlyComputeNs = 0;
        NoiseChunk.fillAllDirectlyOverheadNs = 0;
        NoiseChunk.fillAllDirectlyCount = 0;
        NoiseChunk.fillAllDirectlyCalls = 0;
        team.visceral.organellium.engine.func.node.Ap2.ap2FillArrayTotalNs = 0;
        team.visceral.organellium.engine.func.node.Ap2.ap2FillArrayAllocNs = 0;
        team.visceral.organellium.engine.func.node.Ap2.ap2FillArrayArg1Ns = 0;
        team.visceral.organellium.engine.func.node.Ap2.ap2FillArrayArg2Ns = 0;
        team.visceral.organellium.engine.func.node.Ap2.ap2FillArrayCombineNs = 0;
        team.visceral.organellium.engine.func.node.Ap2.ap2FillArrayCalls = 0;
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
        long t0 = System.nanoTime();

        // F8.4.D.6: start the timeline clock so outliers can be timestamped.
        team.visceral.organellium.impl.bridge.dfc.TimelineLogger.startFill();

        NoiseSettings engineSettings = NoiseSettings.create(
            settings.noiseSettings().minY(), settings.noiseSettings().height(), 1, 2);
        ChunkPos chunkPos = chunk.getPos();
        int minBlockX = chunkPos.getMinBlockX();
        int minBlockZ = chunkPos.getMinBlockZ();

        NoiseRouter engineRouter = EngineRouterAdapter.fromVanilla(randomState.router());

        long t1 = System.nanoTime();

        FluidPicker enginePicker = FluidPicker.vanilla(settings.seaLevel(),
            FluidKindMapper.fromBlockState(settings.defaultFluid()));
        PositionalRandomFactory engineRandom = aquiferRandom;

        NoiseChunk engineChunk = NoiseChunk.forChunk(
            engineSettings, minBlockX, minBlockZ,
            DensityFunctions.BeardifierMarker.INSTANCE);

        engineChunk.setInitialDensityNoJaggedness(engineRouter.initialDensityWithoutJaggedness());

        NoiseRouter wrappedRouter = engineRouter.mapAll(engineChunk::wrap);

        DensityFunction density = engineChunk.wrap(DensityFunctions.cacheAllInCell(
            DensityFunctions.add(wrappedRouter.finalDensity(),
                DensityFunctions.BeardifierMarker.INSTANCE)));

        Aquifer engineAquifer = Aquifer.create(
            engineChunk, minBlockX, minBlockZ, wrappedRouter, engineRandom,
            engineSettings.minY(), engineSettings.height(), enginePicker);

        long t2 = System.nanoTime();

        Heightmap oceanFloor = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG);
        Heightmap worldSurface = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);

        int cellWidth = engineChunk.cellWidth();
        int cellHeight = engineChunk.cellHeight();
        int cellCountXZ = engineChunk.cellCountXZ(); // 16/cellWidth
        int cellCountY = engineChunk.cellCountY();
        int cellNoiseMinY = engineChunk.cellNoiseMinY();

        BlockPos.MutableBlockPos mutable = new BlockPos.MutableBlockPos();

        // F8.4.X: FastBlockSetter — bypass setBlockState with direct palette writes
        FastBlockSetter fastSetter = new FastBlockSetter();
        int lastFastSectionIndex = -1;
        boolean[] modifiedSections = new boolean[chunk.getSectionsCount()];

        engineChunk.initializeForFirstCellX();

        long loopStart = System.nanoTime();
        long densityNs = 0, aquiferNs = 0, interpNs = 0, heightmapNs = 0, blockSetNs = 0, sectionNs = 0;
        long updateYNs = 0, updateXNs = 0, updateZNs = 0, selectCellNs = 0, advanceCellNs = 0, swapSlicesNs = 0, computeCallNs = 0;

        for (int cellX = 0; cellX < cellCountXZ; cellX++) {
            long tAdv0 = System.nanoTime();
            engineChunk.advanceCellX(cellX);
            advanceCellNs += System.nanoTime() - tAdv0;

            for (int cellZ = 0; cellZ < cellCountXZ; cellZ++) {
                int sectionIndex = chunk.getSectionsCount() - 1;
                net.minecraft.world.level.chunk.LevelChunkSection section = chunk.getSection(sectionIndex);

                for (int cellY = cellCountY - 1; cellY >= 0; cellY--) {
                    long tSel0 = System.nanoTime();
                    engineChunk.selectCellYZ(cellY, cellZ);
                    selectCellNs += System.nanoTime() - tSel0;

                    for (int inCellY = cellHeight - 1; inCellY >= 0; inCellY--) {
                        int blockY = (cellNoiseMinY + cellY) * cellHeight + inCellY;
                        int sectionY = blockY & 15;

                        long tSec0 = System.nanoTime();
                        int newSectionIndex = chunk.getSectionIndex(blockY);
                        if (sectionIndex != newSectionIndex) {
                            sectionIndex = newSectionIndex;
                            section = chunk.getSection(newSectionIndex);
                            // F8.4.X: reinitialize fast setter for new section
                            if (lastFastSectionIndex != sectionIndex) {
                                fastSetter.init(section, settings.defaultBlock());
                                lastFastSectionIndex = sectionIndex;
                            }
                        }
                        sectionNs += System.nanoTime() - tSec0;

                        double deltaY = (double) inCellY / cellHeight;
                        long tInterp0 = System.nanoTime();
                        engineChunk.updateForY(blockY, deltaY);
                        updateYNs += System.nanoTime() - tInterp0;

                        for (int inCellX = 0; inCellX < cellWidth; inCellX++) {
                            int blockX = minBlockX + cellX * cellWidth + inCellX;
                            int sectionX = blockX & 15;
                            double deltaX = (double) inCellX / cellWidth;
                            
                            long tUpdX0 = System.nanoTime();
                            engineChunk.updateForX(blockX, deltaX);
                            updateXNs += System.nanoTime() - tUpdX0;

                            for (int inCellZ = 0; inCellZ < cellWidth; inCellZ++) {
                                int blockZ = minBlockZ + cellZ * cellWidth + inCellZ;
                                int sectionZ = blockZ & 15;
                                double deltaZ = (double) inCellZ / cellWidth;
                                
                                long tUpdZ0 = System.nanoTime();
                                engineChunk.updateForZ(blockZ, deltaZ);
                                updateZNs += System.nanoTime() - tUpdZ0;

                                long da = System.nanoTime();
                                double densityValue = density.compute(engineChunk);
                                FluidKind kind = engineAquifer.computeSubstance(engineChunk, densityValue);
                                long db = System.nanoTime();
                                computeCallNs += (db - da);
                                densityNs += (db - da);
                                aquiferNs += (db - da);
                                BlockState state = FluidKindMapper.toBlockState(kind);
                                if (state == null) {
                                    state = settings.defaultBlock();
                                }

                                if (state != net.minecraft.world.level.block.Blocks.AIR.defaultBlockState()) {
                                    // F8.4.X: fast path — write palette ID directly to storage
                                    long tBs0 = System.nanoTime();
                                    if (fastSetter.isReady()) {
                                        if (kind != null) {
                                            fastSetter.setByFluidKind(sectionX, sectionY, sectionZ, kind);
                                        } else {
                                            fastSetter.setSolid(sectionX, sectionY, sectionZ);
                                        }
                                        modifiedSections[sectionIndex] = true;
                                    } else {
                                        section.setBlockState(sectionX, sectionY, sectionZ, state, false);
                                    }
                                    blockSetNs += System.nanoTime() - tBs0;

                                    long tHm0 = System.nanoTime();
                                    oceanFloor.update(sectionX, blockY, sectionZ, state);
                                    worldSurface.update(sectionX, blockY, sectionZ, state);
                                    heightmapNs += System.nanoTime() - tHm0;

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

            long tSwap0 = System.nanoTime();
            engineChunk.swapSlices();
            swapSlicesNs += System.nanoTime() - tSwap0;
        }

        engineChunk.stopInterpolation();

        // F8.4.X: recalculate block counts for sections modified via fast path
        if (fastSetter.isReady()) {
            for (int i = 0; i < modifiedSections.length; i++) {
                if (modifiedSections[i]) {
                    chunk.getSection(i).recalcBlockCounts();
                }
            }
        }

        long t3 = System.nanoTime();
        // Accumulate timing for the mixin log (every TIMING_LOG_INTERVAL fills).
        totalRouterNs += (t1 - t0);
        totalAquiferInitNs += (t2 - t1);
        totalLoopNs += (t3 - loopStart);
        totalDensityNs += densityNs;
        totalAquiferNs += aquiferNs;
        totalInterpNs += interpNs;
        totalHeightmapNs += heightmapNs;
        totalBlockSetNs += blockSetNs;
        totalSectionNs += sectionNs;
        totalUpdateYNs += updateYNs;
        totalUpdateXNs += updateXNs;
        totalUpdateZNs += updateZNs;
        totalSelectCellNs += selectCellNs;
        totalAdvanceCellNs += advanceCellNs;
        totalSwapSlicesNs += swapSlicesNs;
        totalComputeCallNs += computeCallNs;
        totalFills++;

        return chunk;
    }
}
