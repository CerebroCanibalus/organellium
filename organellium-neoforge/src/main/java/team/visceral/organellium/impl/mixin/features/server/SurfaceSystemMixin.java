// [DELTA] Organellium (2026-08-28) - Module: neoforge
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
import team.visceral.organellium.impl.server.SurfaceFastSetter;
import team.visceral.organellium.impl.server.gpu.OrganelliumSurfaceRuleKernels;

import java.util.HashMap;
import java.util.Map;

/**
 * [DELTA] P1 SUPERFICIE + W-GPU S3:
 * - CPU fast path: activa SurfaceFastSetter durante buildSurface para bypass
 *   setBlockState vanilla (escritura directa a BitStorage).
 * - GPU path: evalúa surface rules en GPU (kill switch organellium.gpu.surface).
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
    private static final ThreadLocal<int[]> organellium$tlBiomes = ThreadLocal.withInitial(() -> new int[256]);
    @Unique
    private static final ThreadLocal<int[]> organellium$tlSurfaceY = ThreadLocal.withInitial(() -> new int[256]);
    @Unique
    private static final ThreadLocal<int[]> organellium$tlWaterHeight = ThreadLocal.withInitial(() -> new int[256]);
    @Unique
    private static final ThreadLocal<float[]> organellium$tlSurfaceDepth = ThreadLocal.withInitial(() -> new float[256]);
    @Unique
    private static final ThreadLocal<float[]> organellium$tlNoise = ThreadLocal.withInitial(() -> new float[256]);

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

        // P1 SUPERFICIE: DISABLED — per-call overhead (ThreadLocal + IdentityHashMap + reflection)
        // EXCEEDS savings from avoiding vanilla palette resize. Vanilla setBlockState is already
        // well-optimized for SURFACE. Measured: SURFACE +35% WORSE with bypass ON.
        // SurfaceFastSetter.activate(chunk);

        if (!ORGANELLIUM_GPU_SURFACE) return;

        try {
            int chunkMinX = chunk.getPos().getMinBlockX();
            int chunkMinZ = chunk.getPos().getMinBlockZ();
            int minHeight = context.getMinGenY();

            int[] biomes = organellium$tlBiomes.get();
            int[] surfaceYArr = organellium$tlSurfaceY.get();
            int[] waterHeightArr = organellium$tlWaterHeight.get();
            float[] surfaceDepth = organellium$tlSurfaceDepth.get();
            float[] noiseValues = organellium$tlNoise.get();

            // Use FULL chunk Y range to avoid fragmentation between chunks.
            // Band optimization (per-column surface ± margin) caused visible seams
            // because adjacent chunks processed different Y ranges.
            int globalMaxY = minHeight + context.getGenDepth() - 1;
            int globalMinY = minHeight;

            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    int colIdx = z * 16 + x;

                    int surfaceY = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, x, z);

                    var biomeHolder = biomeManager.getBiome(new BlockPos(chunkMinX + x, surfaceY, chunkMinZ + z));
                    // Hash must match compiler: ResourceKey.location().toString().hashCode() & 0xFFFF
                    if (biomeHolder != null && biomeHolder.unwrapKey().isPresent()) {
                        biomes[colIdx] = biomeHolder.unwrapKey().get().location().toString().hashCode() & 0xFFFF;
                    } else {
                        biomes[colIdx] = 0;
                    }

                    // stoneDepthArr is unused now (kernel computes sd from iteration counter)
                    surfaceYArr[colIdx] = surfaceY;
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
                    ruleSource, palette, biomes, surfaceYArr, waterHeightArr,
                    surfaceDepth, noiseValues, bandHeight, globalMinY
            );

            if (results != null) {
                int applied = 0;
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        for (int y = 0; y < bandHeight; y++) {
                            int idx = y * 256 + z * 16 + x;
                            int stateId = results[idx];
                            if (stateId > 0 && stateId < ORGANELLIUM_PALETTE_SIZE) {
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

    /**
     * P1 SUPERFICIE: DISABLED — see HEAD comment.
     */
    @Inject(method = "buildSurface", at = @At("RETURN"))
    private void organellium$deactivateFastSetter(
            RandomState randomState,
            BiomeManager biomeManager,
            Registry<Biome> biomeRegistry,
            boolean p_224652_,
            WorldGenerationContext context,
            ChunkAccess chunk,
            NoiseChunk noiseChunk,
            SurfaceRules.RuleSource ruleSource,
            CallbackInfo ci) {
        // SurfaceFastSetter.deactivate();
    }

    @Unique
    private static int organellium$computeWaterHeight(ChunkAccess chunk, int x, int z) {
        // Vanilla logic: scan from WORLD_SURFACE_WG+1 downward; track waterHeight when fluid found.
        // Optimization: use OCEAN_FLOOR_WG heightmap as starting point (cheap, O(1)).
        // OCEAN_FLOOR_WG already points to highest non-empty block, which is where water would surface.
        int chunkMinX = chunk.getPos().getMinBlockX();
        int chunkMinZ = chunk.getPos().getMinBlockZ();
        int startY = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, x, z);
        // Scan down from surface (typically 5-10 blocks max to find water in overworld)
        int minScan = Math.max(startY - 16, chunk.getMinBuildHeight());
        for (int y = startY; y >= minScan; y--) {
            BlockState state = chunk.getBlockState(new BlockPos(chunkMinX + x, y, chunkMinZ + z));
            if (!state.getFluidState().isEmpty()) {
                return y; // absolute Y
            }
        }
        // Vanilla uses Integer.MIN_VALUE as sentinel for "no water found"
        // WaterConditionSource has special case: if waterHeight == MIN_VALUE → always true
        return Integer.MIN_VALUE;
    }
}
