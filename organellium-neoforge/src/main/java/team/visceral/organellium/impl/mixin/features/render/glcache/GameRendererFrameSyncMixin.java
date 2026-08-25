package team.visceral.organellium.impl.mixin.features.render.glcache;

import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.impl.render.glcache.ProgramBindCache;

/**
 * Marks the program-bind cache stale once per frame so the first bind always executes.
 * This bounds the damage of any external code calling raw {@code glUseProgram}
 * (bypassing {@code GlStateManager}) to a single frame.
 */
// [DELTA] — Módulo ProgramBindCache: resync por frame.
@Mixin(GameRenderer.class)
public abstract class GameRendererFrameSyncMixin {

    @Inject(method = "render(Lnet/minecraft/client/DeltaTracker;Z)V", at = @At("HEAD"))
    private void organellium$onFrameStart(DeltaTracker deltaTracker, boolean renderLevel, CallbackInfo ci) {
        ProgramBindCache.markFrameStart();
    }
}
