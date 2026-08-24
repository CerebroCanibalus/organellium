package team.visceral.organellium.impl.server.fastnoise;

import it.unimi.dsi.fastutil.objects.ObjectArraySet;
import java.lang.reflect.Field;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.SingleValuePalette;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;

/**
 * W3.10: Port FastWorldgen.populateNoise 1.21.1 a Mojang mappings.
 *
 * <p>Reemplaza el ciclo triple-nested de {@code NoiseBasedChunkGenerator.doFill} con
 * uno que escribe DIRECTO al {@code long[]} del BitStorage via
 * {@link OrganelliumFastChunkSection}, evitando el overhead de vanilla
 * ({@code PalettedContainer.getAndSetUnchecked} + counts incrementales por bloque).
 *
 * <p><b>Ganancia esperada</b>: ~1.69x en fill noise (FastNoise 1.21.1).
 *
 * <p><b>Adaptación Mojang 1.21.1</b>:
 * <ul>
 *   <li>Yarn {@code ChunkNoiseSampler} (clase separada) = Mojang {@link NoiseChunk} (todo integrado).</li>
 *   <li>Yarn {@code sampleBlockState()} = Mojang {@code NoiseChunk.getInterpolatedState()} (protected, accesible).</li>
 *   <li>Yarn {@code getHorizontalCellBlockCount()} = Mojang {@code NoiseChunk.cellWidth()} (protected).</li>
 *   <li>Yarn {@code getVerticalCellBlockCount()} = Mojang {@code NoiseChunk.cellHeight()} (protected).</li>
 *   <li>Yarn {@code AquiferSampler} = Mojang {@link Aquifer} (interface).</li>
 *   <li>Yarn {@code getAquiferSampler()} = Mojang {@code NoiseChunk.aquifer()} (público).</li>
 *   <li>Yarn {@code markBlockForPostprocessing} = Mojang {@code ChunkAccess.markPosForPostprocessing}.</li>
 * </ul>
 */
public final class OrganelliumNoiseFillDispatcher {

    public static final BlockState AIR = Blocks.AIR.defaultBlockState();

    // === Reflection cached fields (módulo system workaround) ===
    private static final Field LEVEL_CHUNK_SECTION_STATES_FIELD;
    private static final Field PALETTED_CONTAINER_DATA_FIELD;

    static {
        try {
            LEVEL_CHUNK_SECTION_STATES_FIELD = LevelChunkSection.class.getDeclaredField("states");
            LEVEL_CHUNK_SECTION_STATES_FIELD.setAccessible(true);
            PALETTED_CONTAINER_DATA_FIELD = PalettedContainer.class.getDeclaredField("data");
            PALETTED_CONTAINER_DATA_FIELD.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new RuntimeException("OrganelliumNoiseFillDispatcher: cannot init reflection cache", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> PalettedContainer.Data<T> getData(PalettedContainer<T> container) {
        try {
            return (PalettedContainer.Data<T>) PALETTED_CONTAINER_DATA_FIELD.get(container);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Cannot read PalettedContainer.data", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static PalettedContainer<BlockState> getStatesContainer(LevelChunkSection section) {
        try {
            return (PalettedContainer<BlockState>) LEVEL_CHUNK_SECTION_STATES_FIELD.get(section);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Cannot read LevelChunkSection.states", e);
        }
    }

    /**
     * Indica si el chunk está completamente vacío (todas las secciones son
     * SingularPalette). Si lo está, el bypass es seguro (no hay state previo
     * que perder).
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static boolean isEmpty(ChunkAccess chunk) {
        LevelChunkSection[] sections = chunk.getSections();
        for (LevelChunkSection section : sections) {
            if (section == null) continue;
            // Si la palette NO es SingleValuePalette, hay contenido previo -> no vacío.
            PalettedContainer<BlockState> states = getStatesContainer(section);
            PalettedContainer.Data<BlockState> data = getData(states);
            if (!(data.palette() instanceof SingleValuePalette)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Fast path del doFill de {@code NoiseBasedChunkGenerator}.
     *
     * <p>Mantiene paridad con vanilla pero:
     * <ul>
     *   <li>Usa {@link OrganelliumFastChunkSection} para escribir directo al long[].</li>
     *   <li>NO llama {@code setBlockState} per-bloque (evita counts incrementales).</li>
     *   <li>Llama {@code recalculateCounts()} UNA VEZ al final del fill (no per write).</li>
     *   <li>Difiere {@code Heightmap.populateHeightmaps} al final (vanilla lo hace per write).</li>
     *   <li>Maneja aquifer fluid ticks (markPosForPostprocessing).</li>
     * </ul>
     *
     * <p>Reproduce el ciclo de {@code NoiseBasedChunkGenerator.doFill} exactamente:
     * mismo cell iteration order, mismas condiciones (state==AIR skip,
     * debugPreliminarySurfaceLevel, aquifer fluid ticks).
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void populateNoise(
            NoiseChunk noiseChunk,
            BlockState defaultBlock,
            ChunkAccess chunk,
            int minimumCellY,
            int cellHeight,
            OrganelliumFastChunkSection[] fastSections,
            int minimumY) {

        ChunkPos chunkPos = chunk.getPos();
        int chunkStartX = chunkPos.getMinBlockX();
        int chunkStartZ = chunkPos.getMinBlockZ();
        Aquifer aquifer = noiseChunk.aquifer();
        BlockPos.MutableBlockPos mutable = new BlockPos.MutableBlockPos();

        // cellWidth y cellHeight en 1.21.1 Mojang son protected en NoiseChunk.
        // Accedemos via NoiseChunkAccessor (Mixin @Invoker).
        int cellWidth = ((NoiseChunkAccessor) (Object) noiseChunk).organellium$cellWidth();
        int verticalCellBlockCount = ((NoiseChunkAccessor) (Object) noiseChunk).organellium$cellHeight();
        int i1 = 16 / cellWidth;
        int j1 = 16 / cellWidth;

        LevelChunkSection[] sections = chunk.getSections();

        for (int cellX = 0; cellX < i1; cellX++) {
            noiseChunk.advanceCellX(cellX);

            for (int cellZ = 0; cellZ < j1; cellZ++) {
                int i2 = chunk.getSectionsCount() - 1;
                LevelChunkSection levelChunkSection = chunk.getSection(i2);

                for (int cellY = cellHeight - 1; cellY >= 0; cellY--) {
                    noiseChunk.selectCellYZ(cellY, cellZ);

                    for (int verticalCellBlock = verticalCellBlockCount - 1;
                         verticalCellBlock >= 0;
                         verticalCellBlock--) {
                        int blockY = (minimumCellY + cellY) * verticalCellBlockCount + verticalCellBlock;
                        int blockYInSection = blockY & 15;
                        double verticalCellProgress =
                                (double) verticalCellBlock / (double) verticalCellBlockCount;
                        noiseChunk.updateForY(blockY, verticalCellProgress);

                        int sectionIdx = (blockY - minimumY) >> 4;

                        for (int cellBlockX = 0; cellBlockX < cellWidth; cellBlockX++) {
                            int blockX = chunkStartX + cellX * cellWidth + cellBlockX;
                            int blockXInSection = blockX & 15;
                            double cellXProgress = (double) cellBlockX / (double) cellWidth;
                            noiseChunk.updateForX(blockX, cellXProgress);

                            for (int cellBlockZ = 0; cellBlockZ < cellWidth; cellBlockZ++) {
                                int blockZ = chunkStartZ + cellZ * cellWidth + cellBlockZ;
                                int blockZInSection = blockZ & 15;
                                double cellZProgress = (double) cellBlockZ / (double) cellWidth;
                                noiseChunk.updateForZ(blockZ, cellZProgress);

                                BlockState blockstate = ((NoiseChunkAccessor) (Object) noiseChunk).organellium$getInterpolatedState();
                                if (blockstate == null) {
                                    blockstate = defaultBlock;
                                }

                                // debugPreliminarySurfaceLevel (vanilla siempre retorna lo mismo en prod).
                                // Saltamos la llamada — el método retorna blockstate sin cambios.
                                // blockstate = this.debugPreliminarySurfaceLevel(noisechunk, l3, l2, k4, blockstate);

                                if (blockstate != AIR && !SharedConstants.debugVoidTerrain(chunk.getPos())) {
                                    // Get/create FastChunkSection for this sectionIdx.
                                    if (i2 != chunk.getSectionIndex(blockY)) {
                                        i2 = chunk.getSectionIndex(blockY);
                                        levelChunkSection = chunk.getSection(i2);
                                    }

                                    OrganelliumFastChunkSection fastSection = fastSections[sectionIdx];
                                    if (fastSection == null) {
                                        fastSection = (fastSections[sectionIdx] = new OrganelliumFastChunkSection(levelChunkSection));
                                    }

                                    if (blockstate == null) {
                                        fastSection.setDefaultBlockState(blockXInSection, blockYInSection, blockZInSection, defaultBlock);
                                    } else {
                                        fastSection.setBlockState(blockXInSection, blockYInSection, blockZInSection, blockstate);
                                    }

                                    // Aquifer fluid tick handling (idéntico a vanilla).
                                    if (aquifer.shouldScheduleFluidUpdate() && !blockstate.getFluidState().isEmpty()) {
                                        mutable.set(blockX, blockY, blockZ);
                                        chunk.markPosForPostprocessing(mutable);
                                    }
                                }
                            }
                        }
                    }
                }
            }

            noiseChunk.swapSlices();
        }

        noiseChunk.stopInterpolation();

        // Recalcular counts + heightmaps UNA VEZ por sección (no per-write).
        for (OrganelliumFastChunkSection fastSection : fastSections) {
            if (fastSection != null) {
                fastSection.recalculateCounts();
            }
        }

        // Heightmap (vanilla lo hace per-write, nosotros al final — mismo resultado).
        // En Mojang 1.21.1: primeHeightmaps(ChunkAccess, Set<Heightmap.Types>).
        Heightmap.primeHeightmaps(
                chunk,
                ObjectArraySet.of(Heightmap.Types.OCEAN_FLOOR_WG, Heightmap.Types.WORLD_SURFACE_WG));

        // Marcar el chunk como dirty (vanilla lo hace per-write via setBlockState).
        chunk.setUnsaved(true);
    }
}
