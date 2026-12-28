// [DELTA] LUMINA PERF (2026-12-21) - Sonda `[fases]`: fronteras de Minecraft.tick (tick de cliente).
package team.visceral.organellium.render.mixin.sonda;

import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.render.sonda.FasesFrame;

/**
 * [DELTA] LUMINA PERF (2026-12-21) - El tick de cliente corre ANTES de `beginFrame` (o sea fuera
 * de CPU-busy de FrameTimer); sin esta marca su tiempo se confundia con la espera de GPU entre
 * frames. (o_-)
 */
@Mixin(Minecraft.class)
public abstract class FasesMinecraftMixin {

    @Inject(method = "tick()V", at = @At("HEAD"))
    private void organellium$tickInicio(CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.TICK_INICIO); // (o_-)
    }

    @Inject(method = "tick()V", at = @At("RETURN"))
    private void organellium$tickFin(CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.TICK_FIN); // (o_-)
    }
}
