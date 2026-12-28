// [DELTA] LUMINA PERF (2026-12-21) - Sonda `[fases]`: fronteras de CPU-busy en FrameTimer.
package team.visceral.organellium.render.mixin.sonda;

import net.vulkanmod.vulkan.FrameTimer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.render.sonda.FasesFrame;

/**
 * [DELTA] LUMINA PERF (2026-12-21) - Marca el inicio y el fin del tramo que FrameTimer mide como
 * CPU-busy (`onBeginFrame` corre justo despues de la espera de fences de `beginFrame`;
 * `onEndFrameCpu` justo despues de `submitFrame`). Con estas dos marcas los tramos de
 * {@link FasesFrame} cierran contra el techo `Perf:` del mismo frame. (o_-)
 */
@Mixin(FrameTimer.class)
public abstract class FasesFrameTimerMixin {

    @Inject(method = "onBeginFrame", at = @At("HEAD"))
    private void organellium$marcaInicio(int frame, CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.INICIO); // (o_-)
    }

    @Inject(method = "onEndFrameCpu", at = @At("HEAD"))
    private void organellium$marcaFin(CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.FIN); // (o_-)
    }
}
