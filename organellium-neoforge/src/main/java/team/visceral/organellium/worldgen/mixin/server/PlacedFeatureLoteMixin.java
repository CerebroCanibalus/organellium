// [DELTA] (2026-11-12) - Module: neoforge
//
// LOS PUNTOS DE VACIADO DEL LOTE DE MENAS: HEAD y RETURN de `PlacedFeature.placeWithContext`, que
// es exactamente "una feature en un chunk".
//
// POR QUE AHI Y NO EN `applyBiomeDecoration`: alli el lote creceria hasta el final del STEP y se
// aplicaria por detras de features que no son menas, o sea REORDENANDO el mundo. Aqui se vacia entre
// features, que es donde vanilla tambien cambia de una a otra, y dentro de una feature solo corren
// sus propias colocaciones.
//
// El HEAD parece redundante (el RETURN de la anterior ya vacio) pero es la red: si una feature lanza,
// el lote se queda con venas dentro y el HEAD de la siguiente las aplicaria en el orden equivocado...
// sin el HEAD, se aplicarian aun mas tarde. Se vacia ANTES de que la siguiente feature escriba.
//
// `placeWithContext` es PRIVADO: se inyecta igual (mixin lo permite) y con descriptor completo para
// no depender del nombre a secas.
//
// Kill switch: `-Dorganellium.menas.gpu=true`; el gate vive en `MixinPlugin.getMixins`.
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.features.MenasLote;

@Mixin(PlacedFeature.class)
public abstract class PlacedFeatureLoteMixin {

    @Inject(
            method = "placeWithContext(Lnet/minecraft/world/level/levelgen/placement/PlacementContext;"
                    + "Lnet/minecraft/util/RandomSource;Lnet/minecraft/core/BlockPos;)Z",
            at = @At("HEAD"))
    private void organellium$menasAntes(PlacementContext ctx, RandomSource rng, BlockPos pos,
                                       CallbackInfoReturnable<Boolean> cir) {
        // [DELTA] (2026-11-13) SOLO SE ACUMULA ENTRE MENAS CONSECUTIVAS. Antes se vaciaba en CADA
        // feature, o sea 15 despachos por chunk con 5 venas cada uno: el coste fijo por despacho se
        // comia todo el ahorro. Ahora la mena de despues se suma a la de antes, y el lote se vacia
        // en cuanto aparece una feature que NO es mena -que es el unico punto donde puede escribir
        // algo entre medias-. El ORDEN sigue siendo el de vanilla: dentro del lote se aplica en el
        // orden en que se acumulo, y antes de que escriba nadie mas. (^o^)
        if (!esMena()) {
            MenasLote.volcarPorFeature(ctx.getLevel());
        }
    }

    @Inject(
            method = "placeWithContext(Lnet/minecraft/world/level/levelgen/placement/PlacementContext;"
                    + "Lnet/minecraft/util/RandomSource;Lnet/minecraft/core/BlockPos;)Z",
            at = @At("RETURN"))
    private void organellium$menasDespues(PlacementContext ctx, RandomSource rng, BlockPos pos,
                                          CallbackInfoReturnable<Boolean> cir) {
        if (esMena()) {
            MenasLote.volcarPorFeature(ctx.getLevel());
        }
    }

    /** [DELTA] `PlacedFeature` es un RECORD: `feature()` es publico, no hace falta `@Shadow`. (o_-) */
    private boolean esMena() {
        try {
            return ((PlacedFeature) (Object) this).feature().value().feature() instanceof OreFeature;
        } catch (Throwable t) {
            return false;   // sin resolver: se trata como no-mena y se vacia (nunca deja venas sueltas)
        }
    }
}
