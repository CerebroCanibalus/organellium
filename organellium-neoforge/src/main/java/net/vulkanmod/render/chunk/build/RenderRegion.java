package net.vulkanmod.render.chunk.build;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.levelgen.DebugLevelSource;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.Map;
import java.util.function.Function;

public class RenderRegion implements BlockAndTintGetter {
    public static final int WIDTH = 3;
    public static final int SIZE = WIDTH * WIDTH * WIDTH;

    public static final int BOUNDARY_BLOCK_WIDTH = 2;
    public static final int REGION_BLOCK_WIDTH = 16 + BOUNDARY_BLOCK_WIDTH * 2;
    public static final int BLOCK_COUNT = REGION_BLOCK_WIDTH * REGION_BLOCK_WIDTH * REGION_BLOCK_WIDTH;

    public static final BlockState AIR_BLOCK_STATE = Blocks.AIR.defaultBlockState();

    private final int minSecX, minSecY, minSecZ;
    private final int minX, minY, minZ;
    private final int maxX, maxY, maxZ;
    private final Level level;
    private final int blendRadius;

    private final PalettedContainer<BlockState>[] blockDataContainers;
    private final BlockState[] blockData;
    private final DataLayer[][] lightData;

    private TintCache tintCache;

    // [DELTA] (2026-10-28) H7: paletas de bioma de las 3x3 columnas (ver SectionBiomes). (o_o)
    private final SectionBiomes biomes;

    private final Map<BlockPos, BlockEntity> blockEntityMap;

    private final Function<BlockPos, BlockState> blockStateGetter;

    RenderRegion(Level level, int x, int y, int z, PalettedContainer<BlockState>[] blockData, DataLayer[][] lightData,
                 Map<BlockPos, BlockEntity> blockEntityMap, SectionBiomes biomes) {
        this.level = level;

        this.minSecX = x - 1;
        this.minSecY = y - 1;
        this.minSecZ = z - 1;
        this.minX = (minSecX << 4) + 16 - BOUNDARY_BLOCK_WIDTH;
        this.minZ = (minSecZ << 4) + 16 - BOUNDARY_BLOCK_WIDTH;
        this.minY = (minSecY << 4) + 16 - BOUNDARY_BLOCK_WIDTH;
        this.maxX = minX + REGION_BLOCK_WIDTH;
        this.maxZ = minZ + REGION_BLOCK_WIDTH;
        this.maxY = minY + REGION_BLOCK_WIDTH;

        this.blockDataContainers = blockData;
        this.lightData = lightData;
        this.blockEntityMap = blockEntityMap;
        this.biomes = biomes;

        this.blockData = new BlockState[BLOCK_COUNT];

        this.blockStateGetter = level.isDebug() ? this::debugBlockState : this::defaultBlockState;

        this.blendRadius = Minecraft.getInstance().options.biomeBlendRadius().get();
    }

    public void loadBlockStates() {
        Arrays.fill(blockData, Blocks.AIR.defaultBlockState());

        for(int x = 0; x <= 2; ++x) {
            for(int z = 0; z <= 2; ++z) {
                for(int y = 0; y <= 2; ++y) {
                    final int idx = getSectionIdx(x, y, z);

                    PalettedContainer<BlockState> container = blockDataContainers[idx];

                    if(container == null)
                        continue;

                    int absBlockX = (x + minSecX) << 4;
                    int absBlockY = (y + minSecY) << 4;
                    int absBlockZ = (z + minSecZ) << 4;

                    int tMinX = Math.max(minX, absBlockX);
                    int tMinY = Math.max(minY, absBlockY);
                    int tMinZ = Math.max(minZ, absBlockZ);

                    int tMaxX = Math.min(maxX, absBlockX + 16);
                    int tMaxY = Math.min(maxY, absBlockY + 16);
                    int tMaxZ = Math.min(maxZ, absBlockZ + 16);

                    loadSectionBlockStates(container, blockData,
                            tMinX, tMinY, tMinZ, tMaxX, tMaxY, tMaxZ);

                }
            }
        }

    }

    void loadSectionBlockStates(PalettedContainer<BlockState> container, BlockState[] blockStates,
                                int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {

        for (int y = minY; y < maxY; ++y) {
            for (int z = minZ; z < maxZ; ++z) {
                for (int x = minX; x < maxX; ++x) {
                    final int idx = getBlockIdx(x - this.minX, y - this.minY, z - this.minZ);

                    blockStates[idx] = container != null ?
                            container.get(x & 15, y & 15, z & 15)
                            : Blocks.AIR.defaultBlockState();
                }
            }
        }
    }

    public void initTintCache(TintCache tintCache) {
        this.tintCache = tintCache;
        // [DELTA] (2026-10-28) H7: el cache de tinte recibe las paletas de bioma de esta region. (o_o)
        this.tintCache.init(blendRadius, minSecX + 1, minSecY + 1, minSecZ + 1, this.biomes);
    }

    public BlockState getBlockState(BlockPos blockPos) {
        return blockStateGetter.apply(blockPos);
    }

    public FluidState getFluidState(BlockPos blockPos) {
        return this.getBlockState(blockPos).getFluidState();
    }

    public float getShade(Direction direction, boolean bl) {
        return this.level.getShade(direction, bl);
    }

    public LevelLightEngine getLightEngine() {
        return this.level.getLightEngine();
    }

    public int getBrightness(LightLayer lightLayer, BlockPos blockPos) {
        if (outsideRegion(blockPos.getX(), blockPos.getY(), blockPos.getZ())) {
            return 0;
        }

        int secX = SectionPos.blockToSectionCoord(blockPos.getX()) - this.minSecX;
        int secY = SectionPos.blockToSectionCoord(blockPos.getY()) - this.minSecY;
        int secZ = SectionPos.blockToSectionCoord(blockPos.getZ()) - this.minSecZ;

        DataLayer dataLayer = this.lightData[getSectionIdx(secX, secY, secZ)][lightLayer.ordinal()];
        return dataLayer == null ? 0 : dataLayer.get(blockPos.getX() & 15, blockPos.getY() & 15, blockPos.getZ() & 15);
    }

    public int getRawBrightness(BlockPos blockPos, int i) {
        if (outsideRegion(blockPos.getX(), blockPos.getY(), blockPos.getZ())) {
            return 0;
        }

        int secX = SectionPos.blockToSectionCoord(blockPos.getX()) - this.minSecX;
        int secY = SectionPos.blockToSectionCoord(blockPos.getY()) - this.minSecY;
        int secZ = SectionPos.blockToSectionCoord(blockPos.getZ()) - this.minSecZ;

        DataLayer[] dataLayers = this.lightData[getSectionIdx(secX, secY, secZ)];
        DataLayer skyLightLayer = dataLayers[LightLayer.SKY.ordinal()];
        DataLayer blockLightLayer = dataLayers[LightLayer.BLOCK.ordinal()];

        int relX = blockPos.getX() & 15;
        int relY = blockPos.getY() & 15;
        int relZ = blockPos.getZ() & 15;

        int skyLight = skyLightLayer == null ? 0 : skyLightLayer.get(relX, relY, relZ) - i;
        int blockLight = blockLightLayer == null ? 0 : blockLightLayer.get(relX, relY, relZ);
        return Math.max(skyLight, blockLight);
    }

    @Nullable
    public BlockEntity getBlockEntity(@NotNull BlockPos blockPos) {
        return this.blockEntityMap.get(blockPos);
    }

    public int getBlockTint(BlockPos blockPos, ColorResolver colorResolver) {
        return tintCache.getColor(blockPos, colorResolver);
    }

    public int getMinBuildHeight() {
        return this.level.getMinBuildHeight();
    }

    public int getHeight() {
        return this.level.getHeight();
    }

    public int getSectionIdx(int secX, int secY, int secZ) {
        return WIDTH * ((WIDTH * secY) + secZ) + secX;
    }

    public int getBlockIdx(int x, int y, int z) {
        return REGION_BLOCK_WIDTH * ((REGION_BLOCK_WIDTH * y) + z) + x;
    }

    public boolean outsideRegion(int x, int y, int z) {
        return x < minX || x >= maxX || y < minY || y >= maxY || z < minZ || z >= maxZ;
    }

    public BlockState defaultBlockState(BlockPos blockPos) {
        int x = blockPos.getX();
        int y = blockPos.getY();
        int z = blockPos.getZ();

        if (outsideRegion(x, y, z)) {
            return AIR_BLOCK_STATE;
        }

        x -= minX;
        y -= minY;
        z -= minZ;

        return blockData[getBlockIdx(x, y, z)];
    }

    public BlockState getBlockStateRaw(int x, int y, int z) {
        assert x >= minX && x < maxX && y >= minY && y < maxY && z >= minZ && z < maxZ
            : String.format("Out of bounds block query: (%d, %d, %d) for region min: (%d, %d, %d) max: (%d, %d, %d)",
                            x, y, z, minX, minY, minZ, maxX, maxY, maxZ);

        int rx = x - minX;
        int ry = y - minY;
        int rz = z - minZ;
        if (rx < 0 || rx >= REGION_BLOCK_WIDTH || ry < 0 || ry >= REGION_BLOCK_WIDTH || rz < 0 || rz >= REGION_BLOCK_WIDTH) {
            return AIR_BLOCK_STATE;
        }
        return blockData[REGION_BLOCK_WIDTH * ((REGION_BLOCK_WIDTH * ry) + rz) + rx];
    }

    public int getBrightnessRaw(LightLayer lightLayer, int x, int y, int z) {
        assert x >= minX && x < maxX && y >= minY && y < maxY && z >= minZ && z < maxZ
            : String.format("Out of bounds light query: (%d, %d, %d) for region min: (%d, %d, %d) max: (%d, %d, %d)",
                            x, y, z, minX, minY, minZ, maxX, maxY, maxZ);

        int rx = x - minX;
        int ry = y - minY;
        int rz = z - minZ;
        if (rx < 0 || rx >= REGION_BLOCK_WIDTH || ry < 0 || ry >= REGION_BLOCK_WIDTH || rz < 0 || rz >= REGION_BLOCK_WIDTH) {
            return 0;
        }

        int secX = (x >> 4) - this.minSecX;
        int secY = (y >> 4) - this.minSecY;
        int secZ = (z >> 4) - this.minSecZ;

        int secIdx = WIDTH * ((WIDTH * secY) + secZ) + secX;
        DataLayer dataLayer = this.lightData[secIdx][lightLayer.ordinal()];
        return dataLayer == null ? 0 : dataLayer.get(x & 15, y & 15, z & 15);
    }

    /**
     * [DELTA] TAMIZ EXTRACCION (2026-12-27): vuelca la luz (cielo en bits 0..3, bloque en 4..7) de
     * la rejilla de 18^3 bloques que empieza en (bx, by, bz) a `out` con el indice de
     * `ExtraccionMalla.gridIdx` (gx + 18 * (gy + 18 * gz)). Lee los nibbles de
     * `DataLayer.getData()` recorriendo las 3x3x3 secciones de la region: sustituye a
     * 2 x 5832 `getBrightnessRaw` (cada uno recalculaba seccion e indices). (o_-)
     */
    public void volcarLuz(int bx, int by, int bz, int[] out) {
        for (int scz = 0; scz < WIDTH; scz++) {
            int zAbs = (minSecZ + scz) << 4;
            int gz0 = zAbs - bz;
            if (gz0 >= 18 || gz0 + 16 <= 0) {
                continue;
            }
            int lz0 = Math.max(0, -gz0);
            int lz1 = Math.min(16, 18 - gz0);
            for (int scy = 0; scy < WIDTH; scy++) {
                int yAbs = (minSecY + scy) << 4;
                int gy0 = yAbs - by;
                if (gy0 >= 18 || gy0 + 16 <= 0) {
                    continue;
                }
                int ly0 = Math.max(0, -gy0);
                int ly1 = Math.min(16, 18 - gy0);
                for (int scx = 0; scx < WIDTH; scx++) {
                    int xAbs = (minSecX + scx) << 4;
                    int gx0 = xAbs - bx;
                    if (gx0 >= 18 || gx0 + 16 <= 0) {
                        continue;
                    }
                    int lx0 = Math.max(0, -gx0);
                    int lx1 = Math.min(16, 18 - gx0);
                    DataLayer[] capas = this.lightData[getSectionIdx(scx, scy, scz)];
                    DataLayer cielo = capas[LightLayer.SKY.ordinal()];
                    DataLayer bloque = capas[LightLayer.BLOCK.ordinal()];
                    // Las capas homogeneas (data == null) NO se materializan (getData() las
                    // alocaria y las dejaria escritas en el motor de luz): su valor es el
                    // defaultValue y se lee con un get(). getData() solo si hay contenido
                    // real. Contrato de `LightParityDumper`. (o_-)
                    int fijo = 0;
                    byte[] dc = null;
                    byte[] db = null;
                    if (cielo != null) {
                        if (cielo.isDefinitelyHomogenous()) {
                            fijo = cielo.get(0, 0, 0) & 0xF;
                        } else {
                            dc = cielo.getData();
                        }
                    }
                    if (bloque != null) {
                        if (bloque.isDefinitelyHomogenous()) {
                            fijo |= (bloque.get(0, 0, 0) & 0xF) << 4;
                        } else {
                            db = bloque.getData();
                        }
                    }
                    int baseGx = gx0 + lx0;
                    for (int lz = lz0; lz < lz1; lz++) {
                        int gz = gz0 + lz;
                        int baseZ = lz << 4;
                        for (int ly = ly0; ly < ly1; ly++) {
                            int gy = gy0 + ly;
                            int baseY = (ly << 8) | baseZ;
                            int dest = baseGx + 18 * (gy + 18 * gz);
                            for (int lx = lx0; lx < lx1; lx++) {
                                int idx = baseY | lx;
                                int nib = idx >> 1;
                                int desf = (idx & 1) << 2;
                                int v = fijo;
                                if (dc != null) {
                                    v = (v & 0xF0) | ((dc[nib] >> desf) & 0xF);
                                }
                                if (db != null) {
                                    v = (v & 0x0F) | (((db[nib] >> desf) & 0xF) << 4);
                                }
                                out[dest + lx - lx0] = v;
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * [DELTA] TAMIZ EXTRACCION (2026-12-27): copia los BlockState de la rejilla de 18^3 que empieza
     * en (bx, by, bz) a `out` (indice gx + 18 * (gy + 18 * gz)) con un `arraycopy` por fila X (las
     * 18 referencias son contiguas en `blockData`): sustituye a 5832 `getBlockStateRaw`. (o_-)
     */
    public void volcarEstados(int bx, int by, int bz, BlockState[] out) {
        int rx0 = bx - this.minX;
        int ry0 = by - this.minY;
        int rz0 = bz - this.minZ;
        for (int gz = 0; gz < 18; gz++) {
            int rz = rz0 + gz;
            for (int gy = 0; gy < 18; gy++) {
                int ry = ry0 + gy;
                int src = REGION_BLOCK_WIDTH * ((REGION_BLOCK_WIDTH * ry) + rz) + rx0;
                System.arraycopy(blockData, src, out, 18 * (gy + 18 * gz), 18);
            }
        }
    }

    public BlockState debugBlockState(BlockPos blockPos) {
        int x = blockPos.getX();
        int y = blockPos.getY();
        int z = blockPos.getZ();

        BlockState blockState = null;
        if (y == 60) {
            blockState = Blocks.BARRIER.defaultBlockState();
        }
        else if (y == 70) {
            blockState = DebugLevelSource.getBlockStateFor(x, z);
        }

        return blockState == null ? Blocks.AIR.defaultBlockState() : blockState;
    }
}
