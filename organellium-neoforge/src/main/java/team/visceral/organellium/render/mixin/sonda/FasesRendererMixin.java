// [DELTA] LUMINA PERF (2026-12-21) - Sonda `[fases]`: fronteras de Renderer (preInit, begin, end, submit).
package team.visceral.organellium.render.mixin.sonda;

import net.vulkanmod.vulkan.Renderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.render.sonda.FasesFrame;

/**
 * [DELTA] LUMINA PERF (2026-12-21) - Separa la espera de GPU y el submit del resto del frame:
 * `preInitFrame` (espera de fences + subidas, fuera de CPU-busy), `beginFrame` (wait + acquire de
 * imagen, fuera de CPU-busy), `endFrame`/`submitFrame` (dentro de CPU-busy pero bloqueante: la
 * sonda lo mide en CPU de hilo aparte). (o_-)
 */
@Mixin(Renderer.class)
public abstract class FasesRendererMixin {

    @Inject(method = "preInitFrame", at = @At("HEAD"))
    private void organellium$preInitInicio(CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.PREINIT_INICIO); // (o_-)
    }

    @Inject(method = "preInitFrame", at = @At("RETURN"))
    private void organellium$preInitFin(CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.PREINIT_FIN); // (o_-)
    }

    @Inject(method = "beginFrame", at = @At("HEAD"))
    private void organellium$beginFrameInicio(CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.BEGINFRAME_INICIO); // (o_-)
    }

    @Inject(method = "endFrame", at = @At("HEAD"))
    private void organellium$endFrameInicio(CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.ENDFRAME_INICIO); // (o_-)
    }

    @Inject(method = "submitFrame", at = @At("HEAD"))
    private void organellium$submitInicio(CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.SUBMIT_INICIO); // (o_-)
    }

    @Inject(method = "submitFrame", at = @At("RETURN"))
    private void organellium$submitFin(CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.SUBMIT_FIN); // (o_-)
    }
}
