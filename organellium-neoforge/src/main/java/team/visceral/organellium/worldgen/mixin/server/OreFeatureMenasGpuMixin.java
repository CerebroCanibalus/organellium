// [DELTA] (2026-11-12) - Module: neoforge
//
// EL ENGANCHE: en el HEAD de `OreFeature.place`, si la vena puede ir al device se apunta en el lote
// del hilo y se CANCELA vanilla. `doPlace` (la geometria) no llega a correr en la CPU.
//
// SE DEVUELVE `true` AL CANCELAR, y es correcto: vanilla devuelve `i > 0` (si escribio algo) y ese
// valor solo alimenta un `MutableBoolean` en `PlacedFeature.placeWithContext` cuyo retorno
// `applyBiomeDecoration` IGNORA (verificado en el extract: `ChunkGenerator.java:396`). Si algun dia
// alguien lo usara, habria que devolver el veredicto real y eso obligaria a aplicar la vena antes de
// salir de aqui - y entonces no habria lote.
//
// DESCRIPTOR COMPLETO a proposito: un `method = "place"` a secas es ambiguo con las sobrecargas de
// `Feature` y el mixin no aplicaria en silencio.
//
// Kill switch: `-Dorganellium.menas.gpu=true`; el gate vive en `MixinPlugin.getMixins`.
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.features.MenasLote;

@Mixin(OreFeature.class)
public abstract class OreFeatureMenasGpuMixin {

    @Inject(
            method = "place(Lnet/minecraft/world/level/levelgen/feature/FeaturePlaceContext;)Z",
            at = @At("HEAD"),
            cancellable = true)
    private void organellium$menasGpu(FeaturePlaceContext<OreConfiguration> ctx,
                                      CallbackInfoReturnable<Boolean> cir) {
        if (MenasLote.ofrecer(ctx.level(), ctx.config(), ctx.random(), ctx.origin())) {
            cir.setReturnValue(Boolean.TRUE);
        }
    }
}
