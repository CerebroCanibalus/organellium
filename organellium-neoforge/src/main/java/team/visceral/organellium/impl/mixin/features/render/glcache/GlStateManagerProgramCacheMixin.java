package team.visceral.organellium.impl.mixin.features.render.glcache;

import com.mojang.blaze3d.platform.GlStateManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.impl.render.glcache.ProgramBindCache;

/**
 * Suppresses redundant native {@code glUseProgram} calls.
 *
 * <p>Vanilla does not cache the current shader program (decompiled 1.21.1:
 * {@code _glUseProgram} calls {@code GL20.glUseProgram} unconditionally). Frames issue
 * hundreds of binds, most of them consecutive repeats of the same program.</p>
 *
 * <p>Self-healing: the cache marks itself stale at every frame start
 * (see {@code GameRendererFrameSyncMixin}) and on device context switches, so any
 * third-party code binding programs via raw GL recovers within one frame.</p>
 */
// [DELTA] — Módulo ProgramBindCache: supresión de glUseProgram redundantes.
@Mixin(GlStateManager.class)
public abstract class GlStateManagerProgramCacheMixin {

    @Inject(method = "_glUseProgram", at = @At("HEAD"), cancellable = true)
    private static void organellium$skipRedundantUseProgram(int program, CallbackInfo ci) {
        if (ProgramBindCache.trySkip(program)) {
            ci.cancel();
        }
    }
}
