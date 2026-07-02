package team.visceral.organellium.impl.mixin.features.render.thigl;

import com.mojang.blaze3d.systems.RenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.impl.render.thinl.ThinGL;

/**
 * Syncs ThinGL's state tracker with {@link RenderSystem} state changes so that ThinGL
 * can detect and skip redundant GL calls made by Organellium's own render pipeline.
 *
 * <p>Without this mixin, ThinGL never sees the state changes that {@code RenderSystem}
 * makes (blend, depth, cull, scissor, etc.) — its tracker stays in the initial cleared
 * state and every state change looks "new", negating the benefit of redundant-call
 * elimination.</p>
 *
 * <p>The injectors only update the tracker's internal state — they do NOT suppress or
 * modify the actual GL call, so there is zero risk of breaking vanilla rendering.</p>
 */
@Mixin(RenderSystem.class)
public class RenderSystemThinGLMixin {

    @Inject(method = "enableBlend", at = @At("HEAD"))
    private static void onEnableBlend(CallbackInfo ci) {
        if (ThinGL.enabled()) {
            ThinGL.getInstance().tracker().setBlend(true);
        }
    }

    @Inject(method = "disableBlend", at = @At("HEAD"))
    private static void onDisableBlend(CallbackInfo ci) {
        if (ThinGL.enabled()) {
            ThinGL.getInstance().tracker().setBlend(false);
        }
    }

    @Inject(method = "blendFunc", at = @At("HEAD"))
    private static void onBlendFunc(int srcFactor, int dstFactor, CallbackInfo ci) {
        if (ThinGL.enabled()) {
            ThinGL.getInstance().tracker().setBlendFunc(srcFactor, dstFactor, srcFactor, dstFactor);
        }
    }

    @Inject(method = "blendFuncSeparate", at = @At("HEAD"))
    private static void onBlendFuncSeparate(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha, CallbackInfo ci) {
        if (ThinGL.enabled()) {
            ThinGL.getInstance().tracker().setBlendFunc(srcRgb, dstRgb, srcAlpha, dstAlpha);
        }
    }

    @Inject(method = "enableDepthTest", at = @At("HEAD"))
    private static void onEnableDepthTest(CallbackInfo ci) {
        if (ThinGL.enabled()) {
            ThinGL.getInstance().tracker().setDepthTest(true);
        }
    }

    @Inject(method = "disableDepthTest", at = @At("HEAD"))
    private static void onDisableDepthTest(CallbackInfo ci) {
        if (ThinGL.enabled()) {
            ThinGL.getInstance().tracker().setDepthTest(false);
        }
    }

    @Inject(method = "depthFunc", at = @At("HEAD"))
    private static void onDepthFunc(int func, CallbackInfo ci) {
        if (ThinGL.enabled()) {
            ThinGL.getInstance().tracker().setDepthFunc(func);
        }
    }

    @Inject(method = "depthMask", at = @At("HEAD"))
    private static void onDepthMask(boolean mask, CallbackInfo ci) {
        if (ThinGL.enabled()) {
            ThinGL.getInstance().tracker().setDepthMask(mask);
        }
    }

    @Inject(method = "enableCull", at = @At("HEAD"))
    private static void onEnableCull(CallbackInfo ci) {
        if (ThinGL.enabled()) {
            ThinGL.getInstance().tracker().setCull(true);
        }
    }

    @Inject(method = "disableCull", at = @At("HEAD"))
    private static void onDisableCull(CallbackInfo ci) {
        if (ThinGL.enabled()) {
            ThinGL.getInstance().tracker().setCull(false);
        }
    }

    @Inject(method = "enableScissor", at = @At("HEAD"))
    private static void onEnableScissor(CallbackInfo ci) {
        if (ThinGL.enabled()) {
            ThinGL.getInstance().tracker().setScissor(true);
        }
    }

    @Inject(method = "disableScissor", at = @At("HEAD"))
    private static void onDisableScissor(CallbackInfo ci) {
        if (ThinGL.enabled()) {
            ThinGL.getInstance().tracker().setScissor(false);
        }
    }

    @Inject(method = "viewport", at = @At("HEAD"))
    private static void onViewport(int x, int y, int width, int height, CallbackInfo ci) {
        if (ThinGL.enabled()) {
            ThinGL.getInstance().tracker().setViewport(x, y, width, height);
        }
    }

    @Inject(method = "colorMask", at = @At("HEAD"))
    private static void onColorMask(boolean red, boolean green, boolean blue, boolean alpha, CallbackInfo ci) {
        if (ThinGL.enabled()) {
            ThinGL.getInstance().tracker().setColorMask(red, green, blue, alpha);
        }
    }
}
