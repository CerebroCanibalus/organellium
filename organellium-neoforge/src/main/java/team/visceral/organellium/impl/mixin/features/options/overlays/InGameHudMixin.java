// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.mixin.features.options.overlays;

import team.visceral.organellium.impl.Organellium;
import net.minecraft.client.gui.Gui;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(Gui.class)
public class InGameHudMixin {
    @Redirect(method = "renderCameraOverlays", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;useFancyGraphics()Z"))
    private boolean redirectFancyGraphicsVignette() {
        return Organellium.options().quality.enableVignette;
    }
}
