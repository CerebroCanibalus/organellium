package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.SurfaceSystem;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.impl.server.gpu.OrganelliumSurfaceRuleKernels;

import java.util.HashMap;
import java.util.Map;

/**
 * [DELTA] W-GPU S3: Evalúa surface rules en GPU.
 * Intercepta SurfaceSystem.buildSurface y reemplaza el loop CPU con dispatch GPU.
 * Kill switch: -Dorganellium.gpu.surface=true (default false).
 */
@Mixin(SurfaceSystem.class)
public class SurfaceSystemMixin {

    @Unique
    private static final boolean ORGANELLIUM_GPU_SURFACE = Boolean.getBoolean("organellium.gpu.surface");

    @Unique
    private static final int ORGANELLIUM_PALETTE_SIZE = 64;

    @Unique
    private static final Map<Integer, BlockState> ORGANELLIUM_ID_TO_STATE = new HashMap<>();

    @Unique
    private static final Map<BlockState, Integer> ORGANELLIUM_STATE_TO_ID = new HashMap<>();

    static {
        BlockState[] states = {
            Blocks.AIR.defaultBlockState(),
            Blocks.STONE.defaultBlockState(),
            Blocks.DEEPSLATE.defaultBlockState(),
            Blocks.GRASS_BLOCK.defaultBlockState(),
            Blocks.DIRT.defaultBlockState(),
            Blocks.COARSE_DIRT.defaultBlockState(),
            Blocks.PODZOL.defaultBlockState(),
            Blocks.MYCELIUM.defaultBlockState(),
            Blocks.SAND.defaultBlockState(),
            Blocks.RED_SAND.defaultBlockState(),
            Blocks.GRAVEL.defaultBlockState(),
            Blocks.SANDSTONE.defaultBlockState(),
            Blocks.RED_SANDSTONE.defaultBlockState(),
            Blocks.BEDROCK.defaultBlockState(),
            Blocks.CLAY.defaultBlockState(),
            Blocks.TERRACOTTA.defaultBlockState(),
            Blocks.WHITE_TERRACOTTA.defaultBlockState(),
            Blocks.ORANGE_TERRACOTTA.defaultBlockState(),
            Blocks.MAGENTA_TERRACOTTA.defaultBlockState(),
            Blocks.LIGHT_BLUE_TERRACOTTA.defaultBlockState(),
            Blocks.YELLOW_TERRACOTTA.defaultBlockState(),
            Blocks.LIME_TERRACOTTA.defaultBlockState(),
            Blocks.PINK_TERRACOTTA.defaultBlockState(),
            Blocks.GRAY_TERRACOTTA.defaultBlockState(),
            Blocks.LIGHT_GRAY_TERRACOTTA.defaultBlockState(),
            Blocks.CYAN_TERRACOTTA.defaultBlockState(),
            Blocks.PURPLE_TERRACOTTA.defaultBlockState(),
            Blocks.BLUE_TERRACOTTA.defaultBlockState(),
            Blocks.BROWN_TERRACOTTA.defaultBlockState(),
            Blocks.GREEN_TERRACOTTA.defaultBlockState(),
            Blocks.RED_TERRACOTTA.defaultBlockState(),
            Blocks.BLACK_TERRACOTTA.defaultBlockState(),
            Blocks.PACKED_ICE.defaultBlockState(),
            Blocks.SNOW_BLOCK.defaultBlockState(),
            Blocks.POWDER_SNOW.defaultBlockState(),
            Blocks.ICE.defaultBlockState(),
            Blocks.WATER.defaultBlockState(),
            Blocks.LAVA.defaultBlockState(),
            Blocks.NETHERRACK.defaultBlockState(),
            Blocks.SOUL_SAND.defaultBlockState(),
            Blocks.SOUL_SOIL.defaultBlockState(),
            Blocks.BASALT.defaultBlockState(),
            Blocks.BLACKSTONE.defaultBlockState(),
            Blocks.WARPED_WART_BLOCK.defaultBlockState(),
            Blocks.WARPED_NYLIUM.defaultBlockState(),
            Blocks.NETHER_WART_BLOCK.defaultBlockState(),
            Blocks.CRIMSON_NYLIUM.defaultBlockState(),
            Blocks.END_STONE.defaultBlockState(),
            Blocks.MUD.defaultBlockState(),
            Blocks.CALCITE.defaultBlockState(),
            Blocks.TUFF.defaultBlockState(),
            Blocks.DRIPSTONE_BLOCK.defaultBlockState(),
            Blocks.AMETHYST_BLOCK.defaultBlockState(),
            Blocks.GOLD_ORE.defaultBlockState(),
            Blocks.IRON_ORE.defaultBlockState(),
            Blocks.COAL_ORE.defaultBlockState(),
            Blocks.COPPER_ORE.defaultBlockState(),
            Blocks.DIAMOND_ORE.defaultBlockState(),
            Blocks.EMERALD_ORE.defaultBlockState(),
            Blocks.LAPIS_ORE.defaultBlockState(),
            Blocks.REDSTONE_ORE.defaultBlockState(),
            Blocks.DEEPSLATE_GOLD_ORE.defaultBlockState(),
            Blocks.DEEPSLATE_IRON_ORE.defaultBlockState(),
            Blocks.DEEPSLATE_COAL_ORE.defaultBlockState(),
            Blocks.DEEPSLATE_COPPER_ORE.defaultBlockState(),
        };

        for (int i = 0; i < states.length && i < ORGANELLIUM_PALETTE_SIZE; i++) {
            ORGANELLIUM_ID_TO_STATE.put(i, states[i]);
            ORGANELLIUM_STATE_TO_ID.put(states[i], i);
        }
    }

    @Inject(method = "buildSurface", at = @At("HEAD"), cancellable = true)
    private void organellium$gpuSurfaceRules(
            RandomState randomState,
            BiomeManager biomeManager,
            Registry<Biome> biomeRegistry,
            boolean p_224652_,
            WorldGenerationContext context,
            ChunkAccess chunk,
            NoiseChunk noiseChunk,
            SurfaceRules.RuleSource ruleSource,
            CallbackInfo ci) {

        if (!ORGANELLIUM_GPU_SURFACE) return;

        try {
            int chunkMinX = chunk.getPos().getMinBlockX();
            int chunkMinZ = chunk.getPos().getMinBlockZ();
            int minHeight = context.getMinGenY();

            int[] biomes = new int[256];
            int[] stoneDepthArr = new int[256];
            int[] waterHeightArr = new int[256];
            float[] surfaceDepth = new float[256];
            float[] noiseValues = new float[256];

            // Compute surface band: min/max Y across all columns + margin
            int globalMaxY = Integer.MIN_VALUE;
            int globalMinY = Integer.MAX_VALUE;

            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    int colIdx = z * 16 + x;

                    int surfaceY = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, x, z);

                    // Track band bounds (margin of 32 below, 24 above surface)
                    int colMinY = Math.max(surfaceY - 32, minHeight);
                    int colMaxY = Math.min(surfaceY + 24, minHeight + context.getGenDepth() - 1);
                    globalMinY = Math.min(globalMinY, colMinY);
                    globalMaxY = Math.max(globalMaxY, colMaxY);

                    var biomeHolder = biomeManager.getBiome(new BlockPos(chunkMinX + x, surfaceY, chunkMinZ + z));
                    biomes[colIdx] = biomeHolder != null ? biomeHolder.hashCode() & 0xFFFF : 0;

                    stoneDepthArr[colIdx] = organellium$computeStoneDepth(chunk, x, z);
                    waterHeightArr[colIdx] = organellium$computeWaterHeight(chunk, x, z);

                    // Placeholder noise values
                    surfaceDepth[colIdx] = 0.0f;
                    noiseValues[colIdx] = 0.0f;
                }
            }

            if (globalMinY > globalMaxY) return; // empty chunk

            int bandHeight = globalMaxY - globalMinY + 1;
            int bandOffset = globalMinY - minHeight; // offset into the chunk's Y range

            // Dispatch to GPU with band parameters
            Map<BlockState, Integer> palette = new HashMap<>(ORGANELLIUM_STATE_TO_ID);
            int[] results = OrganelliumSurfaceRuleKernels.evaluate(
                    ruleSource, palette, biomes, stoneDepthArr, waterHeightArr,
                    surfaceDepth, noiseValues, bandHeight, globalMinY
            );

            if (results != null) {
                int applied = 0;
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        for (int y = 0; y < bandHeight; y++) {
                            int idx = y * 256 + z * 16 + x;
                            int stateId = results[idx];
                            if (stateId >= 0 && stateId < ORGANELLIUM_PALETTE_SIZE) {
                                BlockState state = ORGANELLIUM_ID_TO_STATE.get(stateId);
                                if (state != null) {
                                    int worldY = y + globalMinY;
                                    chunk.setBlockState(new BlockPos(chunkMinX + x, worldY, chunkMinZ + z), state, false);
                                    applied++;
                                }
                            }
                        }
                    }
                }
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU")
                        .info("[GPU Surface] Applied {} blocks (band {}-{}, {} levels)", applied, globalMinY, globalMaxY, bandHeight);
                ci.cancel();
            }
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU")
                    .warn("[GPU Surface] Failed, falling back to vanilla: {}", e.getMessage());
        }
    }

    @Unique
    private static int organellium$computeStoneDepth(ChunkAccess chunk, int x, int z) {
        int chunkMinX = chunk.getPos().getMinBlockX();
        int chunkMinZ = chunk.getPos().getMinBlockZ();
        // Start from heightmap surface, not MAX_BUILD_HEIGHT
        int startY = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, x, z);
        int depth = 0;
        for (int y = startY; y >= chunk.getMinBuildHeight(); y--) {
            BlockState state = chunk.getBlockState(new BlockPos(chunkMinX + x, y, chunkMinZ + z));
            if (state.is(Blocks.STONE) || state.is(Blocks.DEEPSLATE) || state.is(Blocks.BEDROCK)) {
                depth++;
            } else {
                break;
            }
        }
        return depth;
    }

    @Unique
    private static int organellium$computeWaterHeight(ChunkAccess chunk, int x, int z) {
        int chunkMinX = chunk.getPos().getMinBlockX();
        int chunkMinZ = chunk.getPos().getMinBlockZ();
        // Start from heightmap surface, not MAX_BUILD_HEIGHT
        int startY = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, x, z);
        for (int y = startY; y >= chunk.getMinBuildHeight(); y--) {
            BlockState state = chunk.getBlockState(new BlockPos(chunkMinX + x, y, chunkMinZ + z));
            if (!state.getFluidState().isEmpty()) {
                return y - chunk.getMinBuildHeight();
            }
        }
        return 0;
    }
}
