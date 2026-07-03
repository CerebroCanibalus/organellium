package team.visceral.organellium.impl.mixin.features.textures.pipeline;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.texture.AbstractTexture;
import org.lwjgl.opengl.EXTTextureFilterAnisotropic;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.impl.render.texture.pipeline.TexturePipelineConfig;

/**
 * Hooks into {@link AbstractTexture#setFilter} to:
 * <ol>
 *   <li>Generate mipmaps on the GPU (via {@code glGenerateMipmap}) instead of relying
 *       solely on the CPU-generated mip chain. When the pipeline is enabled the CPU
 *       side only uploads the base level, so this call is essential.</li>
 *   <li>Force anisotropic filtering (default 16x) for crisper angled surfaces.</li>
 * </ol>
 *
 * <p>Both operations are idempotent — calling them every time the filter is set
 * is safe and has negligible cost.</p>
 */
@Mixin(AbstractTexture.class)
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

        // Generate mipmaps on the GPU — replaces CPU-side generation
        GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D);

        // Force anisotropic filtering
        if (TexturePipelineConfig.anisotropicFiltering()) {
            int level = TexturePipelineConfig.anisotropicLevel();
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, EXTTextureFilterAnisotropic.GL_TEXTURE_MAX_ANISOTROPY_EXT, level);
        }
    }
}
