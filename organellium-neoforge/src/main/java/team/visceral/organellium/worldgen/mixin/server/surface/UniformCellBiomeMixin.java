// [DELTA] Organellium (2026-10-18) - Module: worldgen/mixin/server/surface
//
// INSTALA `UniformCellBiomes` como biome getter del contexto de SURFACE.
// ORIGEN: FastChunkGen (Misanthropy) `opts/worldgen/vanilla/mixin/surface/MixinSurfaceSystem`, MIT.
//
// PUNTO DE INTEGRACION (verificado en el extract, `SurfaceSystem.buildSurface`):
//     SurfaceRules.Context ctx = new SurfaceRules.Context(this, randomState, chunk, noiseChunk,
//             p_224650_::getBiome,          // <- argumento 4 (0-based) del constructor
//             biomeRegistry, worldGenContext);
//
// DOS INYECCIONES Y NO UNA: el handler de `@ModifyArg` recibe SOLO el argumento, no los parametros
// del metodo; y `UniformCellBiomes` necesita el `NoiseBiomeSource` del `BiomeManager`. Se guarda el
// `BiomeManager` en un ThreadLocal en el HEAD y se lee en el `@ModifyArg`.
//
// POR QUE ThreadLocal Y NO UN CAMPO: `buildSurface` corre en VARIOS hilos de worldgen a la vez
// (uno por chunk). Un campo compartido seria una carrera; un ThreadLocal es el mismo patron que ya
// usamos en `SurfaceSystemMixin` para sus buffers.
//
// SI ALGO NO CUADRA, SE DEVUELVE EL GETTER ORIGINAL: sin `BiomeManager` en el ThreadLocal no se
// envuelve nada. El camino vanilla queda intacto y el resultado es identico.
//
// Flag: `organellium.surface.uniformBiome` (default FALSE hasta medir).
package team.visceral.organellium.worldgen.mixin.server.surface;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.SurfaceSystem;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.worldgen.surface.UniformCellBiomes;

import java.util.function.Function;

@Mixin(SurfaceSystem.class)
public abstract class UniformCellBiomeMixin {

    @Unique
    private static final ThreadLocal<BiomeManager> ORGANELLIUM$BIOME_MANAGER = new ThreadLocal<>();

    @Inject(method = "buildSurface", at = @At("HEAD"))
    private void organellium$rememberBiomeManager(RandomState randomState, BiomeManager biomeManager,
                                                  Registry<Biome> biomeRegistry, boolean p_224652_,
                                                  WorldGenerationContext context, ChunkAccess chunk,
                                                  NoiseChunk noiseChunk, SurfaceRules.RuleSource ruleSource,
                                                  CallbackInfo ci) {
        ORGANELLIUM$BIOME_MANAGER.set(biomeManager);
    }

    @Inject(method = "buildSurface", at = @At("RETURN"))
    private void organellium$forgetBiomeManager(RandomState randomState, BiomeManager biomeManager,
                                                Registry<Biome> biomeRegistry, boolean p_224652_,
                                                WorldGenerationContext context, ChunkAccess chunk,
                                                NoiseChunk noiseChunk, SurfaceRules.RuleSource ruleSource,
                                                CallbackInfo ci) {
        ORGANELLIUM$BIOME_MANAGER.remove();
    }

    @ModifyArg(method = "buildSurface",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/SurfaceRules$Context;<init>("
                            + "Lnet/minecraft/world/level/levelgen/SurfaceSystem;"
                            + "Lnet/minecraft/world/level/levelgen/RandomState;"
                            + "Lnet/minecraft/world/level/chunk/ChunkAccess;"
                            + "Lnet/minecraft/world/level/levelgen/NoiseChunk;"
                            + "Ljava/util/function/Function;"
                            + "Lnet/minecraft/core/Registry;"
                            + "Lnet/minecraft/world/level/levelgen/WorldGenerationContext;)V"),
            index = 4)
    private Function<BlockPos, Holder<Biome>> organellium$wrapBiomeGetter(
            Function<BlockPos, Holder<Biome>> getter) {
        final BiomeManager manager = ORGANELLIUM$BIOME_MANAGER.get();
        if (manager == null) {
            // Sin manager no se puede leer la fuente cruda => getter original, sin envolver.
            return getter;
        }
        return new UniformCellBiomes(manager.noiseBiomeSource, getter);
    }
}
