package team.visceral.organellium.impl.mixin.features.textures.pipeline;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.texture.AbstractTexture;
import org.lwjgl.opengl.EXTTextureFilterAnisotropic;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.impl.render.texture.pipeline.TexturePipelineConfig;

/**
 * Hooks into {@link AbstractTexture#setFilter} to force anisotropic filtering
 * (default 16x) for crisper angled surfaces when the texture pipeline is enabled.
 *
 * <p>Mipmap levels are generated on the CPU with improved alpha-weighted blending
 * ({@link team.visceral.organellium.impl.mixin.features.textures.mipmaps.MipmapHelperMixin}).
 * Vanilla's {@code generateMipmaps} still produces all levels — we only replace the
 * blending math, same approach as Iris.</p>
 *
 * <p>The anisotropic {@code texParameter} call is idempotent and has negligible cost
 * per invocation.</p>
 */
@Mixin(AbstractTexture.class)
// [DELTA] — Módulo TexturePipeline: hook de upload de texturas.
// Intercepta la carga de texturas para aplicar el pipeline de upload
// (anisotropic filtering y gestión de mipmaps configurada).
public abstract class AbstractTextureMixin {

    @Shadow
    public abstract int getId();

    @Inject(method = "setFilter", at = @At("TAIL"))
    private void organellium$onSetFilter(boolean blur, boolean mipmap, CallbackInfo ci) {
        // Only apply when the texture pipeline is enabled and mipmaps are requested
        if (!TexturePipelineConfig.enabled() || !mipmap) {
            return;
        }

        int textureId = this.getId();
        if (textureId == -1) {
            return;
        }

        RenderSystem.bindTexture(textureId);

        // Force anisotropic filtering — CPU-generated mipmaps are kept as-is
        if (TexturePipelineConfig.anisotropicFiltering()) {
            int level = TexturePipelineConfig.anisotropicLevel();
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, EXTTextureFilterAnisotropic.GL_TEXTURE_MAX_ANISOTROPY_EXT, level);
        }
    }
}
