package team.visceral.organellium.impl.cauce.snapshot;

import it.unimi.dsi.fastutil.ints.Int2ReferenceMap;
import it.unimi.dsi.fastutil.ints.Int2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.neoforged.neoforge.client.model.data.ModelData;
import net.neoforged.neoforge.client.model.data.ModelDataManager;
import net.neoforged.neoforge.common.world.AuxiliaryLightManager;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import team.visceral.organellium.impl.Organellium;
import team.visceral.organellium.impl.world.ReadableContainerExtended;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

// [DELTA] — Módulo Cauce: snapshot de una sección (16x16x16) para build async.
// Contiene los datos de paleta/bloques/luz de la sección que un worker de Cauce
// necesita para meshear sin tocar el mundo.
public final class SectionSnapshot {
    private static final DataLayer DEFAULT_SKY_LIGHT_ARRAY = new DataLayer(0);
    private static final DataLayer DEFAULT_BLOCK_LIGHT_ARRAY = new DataLayer(0);
    private static final AtomicBoolean LOGGED_SKY_LIGHT_DIAGNOSTIC = new AtomicBoolean(false);

    private final SectionPos pos;

    private final @Nullable PalettedContainerRO<BlockState> blockData;
    private final @Nullable PalettedContainerRO<Holder<Biome>> biomeData;

    private final @Nullable Int2ReferenceMap<BlockEntity> blockEntityMap;
    private final @Nullable Long2ObjectFunction<ModelData> modelDataMap;

    private final @Nullable DataLayer[] lightDataArrays;

    private final AuxiliaryLightManager auxLightManager;
    private final boolean hasOnlyAir;

    public SectionSnapshot(Level world, LevelChunk chunk, @Nullable LevelChunkSection section, SectionPos pos) {
        this.pos = pos;
        this.hasOnlyAir = section == null || section.hasOnlyAir();

        PalettedContainerRO<BlockState> blockData = null;
        PalettedContainerRO<Holder<Biome>> biomeData = null;
        Int2ReferenceMap<BlockEntity> blockEntityMap = null;
        Long2ObjectFunction<ModelData> modelDataMap = null;

        if (section != null) {
            if (!section.hasOnlyAir()) {
                if (!world.isDebug()) {
                    blockData = ReadableContainerExtended.clone(section.getStates());
                } else {
                    blockData = constructDebugWorldContainer(pos);
                }

                blockEntityMap = copyBlockEntities(chunk, pos);
                modelDataMap = copyModelData(world, pos);
            }

            biomeData = ReadableContainerExtended.clone(section.getBiomes());
        }

        this.blockData = blockData;
        this.biomeData = biomeData;
        this.blockEntityMap = blockEntityMap;
        this.modelDataMap = modelDataMap;

        this.lightDataArrays = copyLightData(world, pos);
        this.auxLightManager = chunk.getAuxLightManager(chunk.getPos());
    }

    /**
     * Creates an empty section snapshot for chunks that have not been received yet.
     * Used by Cauce as a fallback for missing neighbor chunks during initial load.
     */
    public static SectionSnapshot empty(Level world, SectionPos pos) {
        return new SectionSnapshot(world, pos);
    }

    private SectionSnapshot(Level world, SectionPos pos) {
        this.pos = pos;
        this.hasOnlyAir = true;

        this.blockData = null;
        this.biomeData = null;
        this.blockEntityMap = null;
        this.modelDataMap = null;

        this.lightDataArrays = new DataLayer[LightLayer.values().length];
        this.lightDataArrays[LightLayer.BLOCK.ordinal()] = DEFAULT_BLOCK_LIGHT_ARRAY;

        if (world.dimensionType().hasSkyLight()) {
            this.lightDataArrays[LightLayer.SKY.ordinal()] = DEFAULT_SKY_LIGHT_ARRAY;
        }

        this.auxLightManager = null;
    }

    @NotNull
    private static PalettedContainer<BlockState> constructDebugWorldContainer(SectionPos pos) {
        var container = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(), PalettedContainer.Strategy.SECTION_STATES);

        if (pos.getY() == 3) {
            BlockState barrier = Blocks.BARRIER.defaultBlockState();
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    container.getAndSetUnchecked(x, 12, z, barrier);
                }
            }
        } else if (pos.getY() == 4) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    container.getAndSetUnchecked(x, 6, z, net.minecraft.world.level.levelgen.DebugLevelSource.getBlockStateFor(
                            SectionPos.sectionToBlockCoord(pos.getX(), x),
                            SectionPos.sectionToBlockCoord(pos.getZ(), z)));
                }
            }
        }

        return container;
    }

    @NotNull
    private static DataLayer[] copyLightData(Level world, SectionPos pos) {
        var arrays = new DataLayer[2];
        arrays[LightLayer.BLOCK.ordinal()] = copyLightArray(world, LightLayer.BLOCK, pos);

        if (world.dimensionType().hasSkyLight()) {
            arrays[LightLayer.SKY.ordinal()] = copyLightArray(world, LightLayer.SKY, pos);
        }

        return arrays;
    }

    @NotNull
    private static DataLayer copyLightArray(Level world, LightLayer type, SectionPos pos) {
        var array = world.getLightEngine()
                .getLayerListener(type)
                .getDataLayerData(pos);

        if (array == null) {
            array = switch (type) {
                case SKY -> DEFAULT_SKY_LIGHT_ARRAY;
                case BLOCK -> DEFAULT_BLOCK_LIGHT_ARRAY;
            };
        }

        // Clone to avoid race conditions with the main light engine updating the array in-place.
        DataLayer cloned = array.copy();

        if (type == LightLayer.SKY && world.dimensionType().hasSkyLight() && !LOGGED_SKY_LIGHT_DIAGNOSTIC.getAndSet(true)) {
            int center = cloned.get(8, 8, 8);
            int min = 15, max = 0;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int v = cloned.get(x, y, z);
                        if (v < min) min = v;
                        if (v > max) max = v;
                    }
                }
            }
            Organellium.logger().info("[LightDebug] SectionSnapshot sky light at {}: center={}, min={}, max={}", pos, center, min, max);
        }

        return cloned;
    }

    @Nullable
    private static Long2ObjectFunction<ModelData> copyModelData(Level level, SectionPos pos) {
        // ModelDataManager.snapshotSectionRegion() throws UnsupportedOperationException if called
        // outside the render thread. Return null and let the build fall back to live model data.
        var manager = level.getModelDataManager();
        if (manager == null) return null;
        Long2ObjectFunction<ModelData> forgeMap;
        try {
            forgeMap = manager.snapshotSectionRegion(pos.x(), pos.y(), pos.z(), pos.x(), pos.y(), pos.z());
        } catch (UnsupportedOperationException e) {
            return null;
        }
        return forgeMap != ModelDataManager.EMPTY_SNAPSHOT ? forgeMap : null;
    }

    @Nullable
    private static Int2ReferenceMap<BlockEntity> copyBlockEntities(LevelChunk chunk, SectionPos pos) {
        BoundingBox box = new BoundingBox(pos.minBlockX(), pos.minBlockY(), pos.minBlockZ(),
                pos.maxBlockX(), pos.maxBlockY(), pos.maxBlockZ());

        Int2ReferenceOpenHashMap<BlockEntity> blockEntities = null;

        for (Map.Entry<BlockPos, BlockEntity> entry : chunk.getBlockEntities().entrySet()) {
            BlockPos blockPos = entry.getKey();
            BlockEntity entity = entry.getValue();

            if (box.isInside(blockPos)) {
                if (blockEntities == null) {
                    blockEntities = new Int2ReferenceOpenHashMap<>();
                }

                blockEntities.put(localBlockIndex(blockPos.getX() & 15, blockPos.getY() & 15, blockPos.getZ() & 15), entity);
            }
        }

        if (blockEntities != null) {
            blockEntities.trim();
        }

        return blockEntities;
    }

    private static int localBlockIndex(int x, int y, int z) {
        return (y << 4 << 4) | (z << 4) | x;
    }

    public SectionPos getPosition() {
        return this.pos;
    }

    public @Nullable PalettedContainerRO<BlockState> getBlockData() {
        return this.blockData;
    }

    public @Nullable PalettedContainerRO<Holder<Biome>> getBiomeData() {
        return this.biomeData;
    }

    public @Nullable Int2ReferenceMap<BlockEntity> getBlockEntityMap() {
        return this.blockEntityMap;
    }

    public @Nullable Long2ObjectFunction<ModelData> getModelDataMap() {
        return this.modelDataMap;
    }

    public AuxiliaryLightManager getAuxLightManager() {
        return this.auxLightManager;
    }

    public boolean hasOnlyAir() {
        return this.hasOnlyAir;
    }

    public @Nullable DataLayer getLightArray(LightLayer lightType) {
        return this.lightDataArrays[lightType.ordinal()];
    }
}
