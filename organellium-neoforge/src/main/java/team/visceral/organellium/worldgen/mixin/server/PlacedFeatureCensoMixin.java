// [DELTA] (2026-10-28) - Module: neoforge
//
// F0-bis, mitad de arriba: cuanto cuesta la UBICACION completa (modificadores incluidos).
//
// `PlacedFeature.placeWithBiomeCheck` -> `placeWithContext` recorre la cadena de `PlacementModifier`
// y dentro esta `BiomeFilter`, que es el sospechoso: llama `getNoiseBiome` por posicion candidata.
// Si este total es MUCHO mayor que la suma de los features, el coste de FEATURES no esta en los
// features y portarlos a la GPU no mueve nada: lo que hay que servir es el BIOMA como producto.
//
// Ese es exactamente el error que este instrumento existe para no repetir (ya nos paso con
// `gpu.surface`: se ataco la etapa barata). (x_x)
//
// Kill switch: -Dorganellium.features.censo=true (default OFF => el mixin ni se aplica).
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.FeaturesCenso;

@Mixin(PlacedFeature.class)
public abstract class PlacedFeatureCensoMixin {

    /** Firma exacta: `placeWithBiomeCheck(WorldGenLevel, ChunkGenerator, RandomSource, BlockPos): boolean`. */
    @Unique
    private static final String organellium$UBICAR =
            "placeWithBiomeCheck(Lnet/minecraft/world/level/WorldGenLevel;Lnet/minecraft/world/level/chunk/ChunkGenerator;"
                    + "Lnet/minecraft/util/RandomSource;Lnet/minecraft/core/BlockPos;)Z";

    /** `{inicio_ns, profundidad}` por hilo, reutilizado. (o_-) */
    @Unique
    private static final ThreadLocal<long[]> organellium$TIEMPO = ThreadLocal.withInitial(() -> new long[2]);

    @Inject(method = "placeWithBiomeCheck", at = @At("HEAD"))
    private void organellium$entra(CallbackInfoReturnable<Boolean> cir) {
        long[] s = organellium$TIEMPO.get();
        if (s[1]++ == 0L) {
            s[0] = System.nanoTime();
        }
    }

    @Inject(method = "placeWithBiomeCheck", at = @At("RETURN"))
    private void organellium$sale(CallbackInfoReturnable<Boolean> cir) {
        long[] s = organellium$TIEMPO.get();
        if (--s[1] != 0L) {
            return;
        }
        FeaturesCenso.ubicacion(System.nanoTime() - s[0]);
    }
}