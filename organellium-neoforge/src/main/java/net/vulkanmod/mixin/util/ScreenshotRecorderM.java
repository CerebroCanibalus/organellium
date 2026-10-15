// [DELTA] Organellium (2026-10-15) - Modificado sobre Volcanic (vendor net/vulkanmod): ver diff contra volcanic-upstream.

package net.vulkanmod.mixin.util;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Screenshot;
import net.vulkanmod.gl.GlTexture;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

@Mixin(Screenshot.class)
public class ScreenshotRecorderM {

    /**
     * @author
     */
    @Overwrite
    public static NativeImage takeScreenshot(RenderTarget target) {
        // [DELTA v13] FIX crash (EXCEPTION_ACCESS_VIOLATION en MemoryUtil.memCopy del
        // readback, ver hs_err): el NativeImage se dimensionaba con target.width/height
        // (1x) pero la textura bindeada puede ser el framebuffer ESCALADO (2x con el
        // supersampling del AA) => el memCopy del readback escribia 4x el tamano del
        // buffer => escritura nativa fuera de rango. Se dimensiona con la textura REAL.
        GlTexture.bindTexture(target.getColorTextureId());

        VulkanImage img = VTextureSelector.getBoundTexture(0);
        int width = (img != null && img.width > 0) ? img.width : target.width;
        int height = (img != null && img.height > 0) ? img.height : target.height;

        NativeImage nativeimage = new NativeImage(width, height, false);

        // Need to submit and wait cmds if screenshot was requested
        // before the end of the frame
        Renderer.getInstance().flushCmds();

        nativeimage.downloadTexture(0, true);
        return nativeimage;
    }
}
