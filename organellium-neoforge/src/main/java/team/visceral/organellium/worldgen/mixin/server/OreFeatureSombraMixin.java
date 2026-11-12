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
        if (MenasSombra.enDoPlace()) {
            return;
        }
        MenasSombra.entrar(ctx.level(), ctx.config(), ctx.random(), ctx.origin());
    }

    @Inject(
            method = "place(Lnet/minecraft/world/level/levelgen/feature/FeaturePlaceContext;)Z",
            at = @At("RETURN"))
    private void organellium$salir(FeaturePlaceContext<OreConfiguration> ctx,
                                   CallbackInfoReturnable<Boolean> cir) {
        if (MenasSombra.enDoPlace()) {
            return;
        }
        MenasSombra.salir(ctx.level(), cir.getReturnValueZ());
    }

    // ---- BISECT (modo `doplace`): compara SOLO el walk, con los argumentos ya calculados por
    // vanilla. Si aqui da difs=0, el fallo esta en la cabecera de `place`; si no, en el walk. (o_-)

    @Inject(method = "doPlace", at = @At("HEAD"))
    private void organellium$entrarDoPlace(net.minecraft.world.level.WorldGenLevel nivel,
                                           net.minecraft.util.RandomSource azar,
                                           OreConfiguration config,
                                           double d0, double d1, double d2, double d3,
                                           double d4, double d5,
                                           int a, int b, int c, int d, int e,
                                           CallbackInfoReturnable<Boolean> cir) {
        if (!MenasSombra.enDoPlace()) {
            return;
        }
        MenasSombra.entrarDoPlace(nivel, azar, config, d0, d1, d2, d3, d4, d5, a, b, c, d, e);
    }

    @Inject(method = "doPlace", at = @At("RETURN"))
    private void organellium$salirDoPlace(net.minecraft.world.level.WorldGenLevel nivel,
                                          net.minecraft.util.RandomSource azar,
                                          OreConfiguration config,
                                          double d0, double d1, double d2, double d3,
                                          double d4, double d5,
                                          int a, int b, int c, int d, int e,
                                          CallbackInfoReturnable<Boolean> cir) {
        if (!MenasSombra.enDoPlace()) {
            return;
        }
        MenasSombra.salirDoPlace(nivel, cir.getReturnValueZ());
    }
}
