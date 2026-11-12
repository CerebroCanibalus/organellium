// [DELTA] (2026-11-12) - Module: neoforge
//
// SOMBRA DE LAS MENAS: engancha `OreFeature.place` para comparar el oraculo `MenaGenerador` con
// vanilla, colocacion a colocacion. Toda la logica vive en `MenasSombra` (que explica el
// procedimiento: foto -> vanilla -> deshacer -> oraculo -> comparar -> reponer).
//
// DESCRIPTOR COMPLETO: `place(Lnet/minecraft/world/level/levelgen/feature/FeaturePlaceContext;)Z`.
// Un `method = "place"` a secas es ambiguo con las sobrecargas de `Feature` y el mixin no aplicaria
// en silencio (landmine de la campana del memo de altura). (x_x)
//
// Kill switch: -Dorganellium.menas.sombra=true (default OFF => el mixin NI SE APLICA; el gate vive
// en `MixinPlugin.getMixins`, no en `shouldApplyMixin`).
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.features.MenasSombra;

@Mixin(OreFeature.class)
public abstract class OreFeatureSombraMixin {

    @Inject(
            method = "place(Lnet/minecraft/world/level/levelgen/feature/FeaturePlaceContext;)Z",
            at = @At("HEAD"))
    private void organellium$entrar(FeaturePlaceContext<OreConfiguration> ctx,
                                    CallbackInfoReturnable<Boolean> cir) {
        MenasSombra.entrar(ctx.level(), ctx.config(), ctx.random(), ctx.origin());
    }

    @Inject(
            method = "place(Lnet/minecraft/world/level/levelgen/feature/FeaturePlaceContext;)Z",
            at = @At("RETURN"))
    private void organellium$salir(FeaturePlaceContext<OreConfiguration> ctx,
                                   CallbackInfoReturnable<Boolean> cir) {
        MenasSombra.salir(ctx.level(), cir.getReturnValueZ());
    }
}
