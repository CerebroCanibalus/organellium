// [DELTA] LUMINA PERF (2026-12-21) - Sonda `[fases]`: fronteras de GameRenderer (render, renderLevel).
package team.visceral.organellium.render.mixin.sonda;

import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.render.sonda.FasesFrame;

/**
 * [DELTA] LUMINA PERF (2026-12-21) - `render` abre/cierra el tramo de GUI y `renderLevel` separa
 * lo anterior al mundo (camara, proyeccion, frustum) de lo posterior (AFTER_LEVEL, mano). (o_-)
 */
@Mixin(GameRenderer.class)
public abstract class FasesGameRendererMixin {

    @Inject(method = "render(Lnet/minecraft/client/DeltaTracker;Z)V", at = @At("HEAD"))
    private void organellium$renderInicio(DeltaTracker deltaTracker, boolean renderLevel, CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.G_RENDER_INICIO); // (o_-)
    }

    @Inject(method = "render(Lnet/minecraft/client/DeltaTracker;Z)V", at = @At("RETURN"))
    private void organellium$renderFin(DeltaTracker deltaTracker, boolean renderLevel, CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.G_RENDER_FIN); // (o_-)
    }

    @Inject(method = "renderLevel(Lnet/minecraft/client/DeltaTracker;)V", at = @At("HEAD"))
    private void organellium$renderLevelInicio(DeltaTracker deltaTracker, CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.G_LEVEL_INICIO); // (o_-)
    }

    @Inject(method = "renderLevel(Lnet/minecraft/client/DeltaTracker;)V", at = @At("RETURN"))
    private void organellium$renderLevelFin(DeltaTracker deltaTracker, CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.G_LEVEL_FIN); // (o_-)
    }
}
