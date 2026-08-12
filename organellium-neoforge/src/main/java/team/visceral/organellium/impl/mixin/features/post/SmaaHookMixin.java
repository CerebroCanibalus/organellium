package team.visceral.organellium.impl.mixin.features.post;

import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.impl.render.post.SmaaConfig;
import team.visceral.organellium.impl.render.post.SmaaPipeline;

/**
 * Applies SMAA post-processing in place of vanilla's framebuffer blit-to-screen.
 * <p>
 * SMAA reads the main FBO color texture (complete world image) and writes directly
 * to the default framebuffer (backbuffer), effectively replacing the vanilla blit
 * with an anti-aliased version. GUI renders on top normally afterward.
 * </p>
 */
//@Mixin(GameRenderer.class) // DISABLED — waiting for correct injection target in 1.21.1
// [DELTA] — Módulo SMAA: hook del post-process para inyectar el paso SMAA.
// Se engancha al final del frame (GameRenderer) y ejecuta SmaaPipeline
// si el módulo está habilitado.
public class SmaaHookMixin {

    @Shadow
    @Final
    Minecraft minecraft;

    private static SmaaPipeline smaaPipeline;

    @Inject(
        method = "render",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/pipeline/RenderTarget;blitToScreen(IIZ)V"
        ),
        cancellable = true
    )
    private void organellium$applySmaa(DeltaTracker deltaTracker, boolean tick, CallbackInfo ci) {
        if (!SmaaConfig.enabled()) return;

        RenderTarget mainTarget = this.minecraft.getMainRenderTarget();
        if (mainTarget == null) return;

        int width = mainTarget.width;
        int height = mainTarget.height;
        if (width <= 0 || height <= 0) return;

        if (smaaPipeline == null) {
            smaaPipeline = new SmaaPipeline();
            smaaPipeline.init(width, height);
        } else {
            smaaPipeline.resize(width, height);
        }

        // SMAA writes directly to backbuffer (default FBO), replacing the vanilla blit
        smaaPipeline.apply(mainTarget.getColorTextureId());

        // Cancel vanilla blitToScreen — we rendered our own version
        ci.cancel();
    }
}
