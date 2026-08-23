package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.SurfaceSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.impl.server.SurfaceFastSetter;

/**
 * P1 SUPERFICIE I4-a+b — activa el SurfaceFastSetter durante buildSurface.
 *
 * <p>El bypass del setBlockState SOLO es válido durante SURFACE (no CARVERS,
 * no FEATURES, no LIGHT). Activamos un ThreadLocal aquí; el mixin en
 * {@code BlockColumn.setBlock} lo consulta para enrutar a la escritura
 * directa a BitStorage. Al cerrar, recalcBlockCounts en las sections tocadas.
 *
 * <p>Si SurfaceFastSetter.init() falla (reflection rota, paleta no apta),
 * el ThreadLocal queda con un setter no-ready → el mixin en BlockColumn
 * cae al fallback vanilla.</p>
 */
// [DELTA] — P1 SUPERFICIE I4-a+b: activar SurfaceFastSetter durante buildSurface.
@Mixin(SurfaceSystem.class)
public abstract class SurfaceSystemMixin {

    @Inject(method = "buildSurface", at = @At("HEAD"))
    private void organellium$activateFastSetter(
            net.minecraft.world.level.levelgen.RandomState randomState,
            net.minecraft.world.level.biome.BiomeManager biomeManager,
            net.minecraft.core.Registry<net.minecraft.world.level.biome.Biome> biomeRegistry,
            boolean useLegacyRandom,
            net.minecraft.world.level.levelgen.WorldGenerationContext context,
            ChunkAccess chunk,
            net.minecraft.world.level.levelgen.NoiseChunk noiseChunk,
            net.minecraft.world.level.levelgen.SurfaceRules.RuleSource ruleSource,
            CallbackInfo ci) {
        SurfaceFastSetter.activate(chunk);
    }

    @Inject(method = "buildSurface", at = @At("RETURN"))
    private void organellium$deactivateFastSetter(
            net.minecraft.world.level.levelgen.RandomState randomState,
            net.minecraft.world.level.biome.BiomeManager biomeManager,
            net.minecraft.core.Registry<net.minecraft.world.level.biome.Biome> biomeRegistry,
            boolean useLegacyRandom,
            net.minecraft.world.level.levelgen.WorldGenerationContext context,
            ChunkAccess chunk,
            net.minecraft.world.level.levelgen.NoiseChunk noiseChunk,
            net.minecraft.world.level.levelgen.SurfaceRules.RuleSource ruleSource,
            CallbackInfo ci) {
        SurfaceFastSetter.deactivate();
    }
}