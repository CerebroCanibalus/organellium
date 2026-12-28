// [DELTA] Organellium (2026-10-15) - Modificado sobre Volcanic (vendor net/vulkanmod): ver diff contra volcanic-upstream.

package net.vulkanmod.mixin.util;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Screenshot;
import net.vulkanmod.gl.GlTexture;
import net.vulkanmod.mixin.texture.image.NativeImageAccessor;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.texture.ImageUtil;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryUtil;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

import static org.lwjgl.vulkan.VK10.VK_FORMAT_R16G16B16A16_SFLOAT;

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

        // [DELTA] CULLING 2.0 F0 (2026-12-20): con Grano/HDR el target escalado es RGBA16F (8 B/px)
        // y NativeImage es RGBA8 (4 B/px). Volcarlo directo escribia 2x dentro del buffer del PNG
        // (EXCEPTION_ACCESS_VIOLATION en jlong_disjoint_arraycopy). Se lee a buffer crudo y se
        // convierte half-float -> 8 bits. (x_x)
        if (img != null && img.format == VK_FORMAT_R16G16B16A16_SFLOAT && img.width == width && img.height == height) {
            long bytes = (long) width * height * 8L;
            long raw = MemoryUtil.nmemAlloc(bytes);
            try {
                ImageUtil.downloadTexture(img, raw);
                long pixels = ((NativeImageAccessor) (Object) nativeimage).getPixels();
                for (int y = 0; y < height; y++) {
                    for (int x = 0; x < width; x++) {
                        long off = raw + ((long) y * width + x) * 8L;
                        int r = byte8(MemoryUtil.memGetShort(off));
                        int g = byte8(MemoryUtil.memGetShort(off + 2));
                        int b = byte8(MemoryUtil.memGetShort(off + 4));
                        int a = byte8(MemoryUtil.memGetShort(off + 6));
                        long out = pixels + ((long) y * width + x) * 4L;
                        MemoryUtil.memPutByte(out, (byte) r);
                        MemoryUtil.memPutByte(out + 1, (byte) g);
                        MemoryUtil.memPutByte(out + 2, (byte) b);
                        MemoryUtil.memPutByte(out + 3, (byte) a);
                    }
                }
            } finally {
                MemoryUtil.nmemFree(raw);
            }
            return nativeimage;
        }

        nativeimage.downloadTexture(0, true);
        return nativeimage;
    }

    private static int byte8(short half) {
        float v = Float.float16ToFloat(half);
        if (Float.isNaN(v)) {
            return 0;
        }
        int q = Math.round(v * 255.0f);
        return q < 0 ? 0 : (q > 255 ? 255 : q);
    }
}
