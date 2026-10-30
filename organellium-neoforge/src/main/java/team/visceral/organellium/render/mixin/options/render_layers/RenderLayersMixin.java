// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.mixin.options.render_layers;

import team.visceral.organellium.Organellium;
import net.minecraft.client.GraphicsStatus;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ItemBlockRenderTypes.class)
public class RenderLayersMixin {
    @Unique
    private static boolean leavesFancy;

    @Redirect(
            method = { "getChunkRenderType", "getMovingBlockRenderType", "getRenderLayers" },
            at = @At(value = "FIELD", target = "Lnet/minecraft/client/renderer/ItemBlockRenderTypes;renderCutout:Z"))
    private static boolean redirectLeavesShouldBeFancy() {
        return leavesFancy;
    }

    @Inject(method = "setFancy", at = @At("RETURN"))
    private static void onSetFancyGraphicsOrBetter(boolean fancyGraphicsOrBetter, CallbackInfo ci) {
        // [DELTA] (2026-10-29) Fase B: hojas siempre transparentes (cutout). El culling se controla
        // por leavesQuality (FAST = agresivo, FANCY = conservador) + opt-in leavesCulling. (μ_μ)
        leavesFancy = true;
    }
}
