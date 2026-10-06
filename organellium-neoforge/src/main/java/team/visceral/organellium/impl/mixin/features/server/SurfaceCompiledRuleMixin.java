// [DELTA]
package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.SurfaceSystem;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.impl.server.surface.CompiledSurfaceRule;
import team.visceral.organellium.impl.server.surface.SurfaceEvalContext;
import team.visceral.organellium.impl.server.surface.SurfaceRuleCompiler;

/**
 * [DELTA] I1: Compilador de reglas de superficie.
 *
 * <p>Reemplaza la evaluacion del arbol de reglas de vanilla por bytecode
 * compilado. Ver ADR 0007 para el diseno completo.
 *
 * <p>Kill switch: {@code organellium.surface.compiledRules} (default OFF).
 */
@Mixin(SurfaceSystem.class)
public class SurfaceCompiledRuleMixin {

    @Unique
    private static final boolean ORGANELLIUM_COMPILED_RULES = Boolean.getBoolean("organellium.surface.compiledRules");

    @Unique
    private static final ThreadLocal<CompiledSurfaceRule> organellium$tlCompiledRule = new ThreadLocal<>();

    @Unique
    private static final ThreadLocal<SurfaceEvalContext> organellium$tlEvalContext = new ThreadLocal<>();

    @Inject(method = "buildSurface", at = @At("HEAD"), cancellable = true)
    private void organellium$compiledSurfaceRules(
        RandomState randomState,
        BiomeManager biomeManager,
        Registry<Biome> biomeRegistry,
        boolean findSpawn,
        WorldGenerationContext context,
        ChunkAccess chunk,
        NoiseChunk noiseChunk,
        SurfaceRules.RuleSource ruleSource,
        CallbackInfo ci
    ) {
        if (!ORGANELLIUM_COMPILED_RULES) return;

        try {
            CompiledSurfaceRule compiledRule = organellium$tlCompiledRule.get();
            if (compiledRule == null) {
                // Compilar el arbol de reglas una vez por RuleSource
                // NOTA: esto es un spike. La implementacion real necesita cachear
                // el compiled rule por RuleSource, no por thread.
                compiledRule = compileRuleSource(ruleSource, context, chunk, noiseChunk);
                organellium$tlCompiledRule.set(compiledRule);
                org.slf4j.LoggerFactory.getLogger("Organellium-Surface")
                    .info("[Compiled Rules] Bytecode compiled: {} instructions, {} block states",
                        compiledRule.bytecode().length, compiledRule.blockStates().length);
            }

            SurfaceEvalContext ctx = organellium$tlEvalContext.get();
            if (ctx == null) {
                ctx = createEvalContext(randomState, noiseChunk, chunk, biomeManager, context);
                organellium$tlEvalContext.set(ctx);
            }

            int chunkMinX = chunk.getPos().getMinBlockX();
            int chunkMinZ = chunk.getPos().getMinBlockZ();

            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    int worldX = chunkMinX + x;
                    int worldZ = chunkMinZ + z;
                    int surfaceY = chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, x, z) + 1;

                    ctx.updateXZ(worldX, worldZ);

                    int stoneDepthAbove = 0;
                    int stoneDepthBelow = 0;
                    int waterHeight = Integer.MIN_VALUE;
                    int minY = chunk.getMinBuildHeight();

                    for (int y = surfaceY; y >= minY; y--) {
                        BlockState blockState = chunk.getBlockState(new BlockPos(worldX, y, worldZ));

                        if (blockState.isAir()) {
                            stoneDepthAbove = 0;
                            stoneDepthBelow = 0;
                        } else if (!blockState.getFluidState().isEmpty()) {
                            if (waterHeight == Integer.MIN_VALUE) {
                                waterHeight = y + 1;
                            }
                        } else {
                            stoneDepthBelow++;
                            int depthAbove = 0;
                            for (int dy = y - 1; dy >= minY - 1; dy--) {
                                if (!ctx.isStone(chunk.getBlockState(new BlockPos(worldX, dy, worldZ)))) {
                                    break;
                                }
                                depthAbove++;
                            }
                            stoneDepthAbove = depthAbove;

                            ctx.updateY(worldX, y, worldZ, stoneDepthAbove, stoneDepthBelow, waterHeight);

                            if (blockState == ctx.getDefaultBlock()) {
                                BlockState result = compiledRule.tryApply(worldX, y, worldZ, ctx);
                                if (result != null) {
                                    chunk.setBlockState(new BlockPos(worldX, y, worldZ), result, false);
                                }
                            }
                        }
                    }
                }
            }

            ci.cancel();
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger("Organellium-Surface")
                .warn("[Compiled Rules] Failed, falling back to vanilla: {}", e.getMessage());
        }
    }

    private static CompiledSurfaceRule compileRuleSource(
        SurfaceRules.RuleSource ruleSource,
        WorldGenerationContext context,
        ChunkAccess chunk,
        NoiseChunk noiseChunk
    ) {
        // Compilar el arbol de reglas a bytecode usando un contexto dummy.
        // El RuleSource es inmutable y compartido entre chunks, asi que el
        // bytecode compilado es valido para todo el mundo.
        return SurfaceRuleCompiler.compile(ruleSource);
    }

    private static SurfaceEvalContext createEvalContext(
        RandomState randomState,
        NoiseChunk noiseChunk,
        ChunkAccess chunk,
        BiomeManager biomeManager,
        WorldGenerationContext context
    ) {
        SurfaceEvalContext.SurfaceSystemRef systemRef = new SurfaceEvalContext.SurfaceSystemRef() {
            @Override
            public int getSurfaceDepth(int x, int z) {
                return 0;
            }

            @Override
            public double getSurfaceSecondary(int x, int z) {
                return 0.0;
            }

            @Override
            public net.minecraft.core.Holder<Biome> getBiome(int x, int y, int z) {
                return biomeManager.getBiome(new BlockPos(x, y, z));
            }

            @Override
            public int getHeight(int x, int z) {
                return chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, x, z);
            }

            @Override
            public BlockState getDefaultBlock() {
                return net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
            }

            @Override
            public int getSeaLevel() {
                return 63;
            }
        };

        return new SurfaceEvalContext(systemRef, randomState, noiseChunk);
    }
}
