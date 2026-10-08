// [DELTA]
package team.visceral.organellium.impl.server.surface;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceSystem;

/**
 * Frame de evaluacion de I1 R2 por buildSurface (ThreadLocal en el mixin).
 *
 * <p>Clase TOP-LEVEL fuera del paquete de mixins: las clases internas de un
 * mixin estan PROHIBIDAS (IllegalClassLoadError "is in a defined mixin
 * package" - leccion 2026-10-07; el spike tenia un inner class + un anonimo
 * y por eso jamas pudo correr con el flag ON).</p>
 *
 * <p>El {@code systemRef} implementa las funciones EXACTAS que vanilla usa en
 * {@code Context.updateXZ} (SurfaceSystem AT'd public) + params capturados de
 * {@code buildSurface}; el heightmap es LOCAL (& 15) como en el STEEP de
 * vanilla.</p>
 */
public final class SurfaceRuleFrame {

    /** null = fail-closed (nodos desconocidos) -> el mixin usa el arbol vanilla. */
    public final CompiledSurfaceRule rule;
    public final SurfaceEvalContext eval;

    private SurfaceRuleFrame(CompiledSurfaceRule rule, SurfaceEvalContext eval) {
        this.rule = rule;
        this.eval = eval;
    }

    public static SurfaceRuleFrame create(
        CompiledSurfaceRule rule,
        RandomState randomState,
        NoiseChunk noiseChunk,
        ChunkAccess chunk,
        BiomeManager biomeManager,
        SurfaceSystem system
    ) {
        final BlockPos.MutableBlockPos biomePos = new BlockPos.MutableBlockPos();
        SurfaceEvalContext.SurfaceSystemRef systemRef = new SurfaceEvalContext.SurfaceSystemRef() {
            @Override
            public int getSurfaceDepth(int x, int z) {
                return system.getSurfaceDepth(x, z);
            }

            @Override
            public double getSurfaceSecondary(int x, int z) {
                return system.getSurfaceSecondary(x, z);
            }

            @Override
            public Holder<Biome> getBiome(int x, int y, int z) {
                return biomeManager.getBiome(biomePos.set(x, y, z));
            }

            @Override
            public int getHeight(int x, int z) {
                // Heightmap: coords LOCALES del chunk en construccion (el
                // STEEP de vanilla usa k,l locales con clamp - aqui &15).
                return chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, x & 15, z & 15);
            }

            @Override
            public BlockState getDefaultBlock() {
                // Solo lo piden integraciones que este camino NO usa (el check
                // `== defaultBlock` queda en vanilla). Placeholder.
                return net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
            }

            @Override
            public int getSeaLevel() {
                return 63;
            }
        };
        return new SurfaceRuleFrame(rule, new SurfaceEvalContext(systemRef, randomState, noiseChunk));
    }
}
