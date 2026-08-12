package team.visceral.organellium.impl.mixin.features.textures.mipmaps;

import team.visceral.organellium.impl.util.color.ColorSRGB;
import net.minecraft.client.renderer.texture.MipmapGenerator;
import net.minecraft.util.FastColor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;

/**
 * Implements a significantly enhanced mipmap downsampling filter (ported from Iris).
 *
 * <p>Only replaces {@code alphaBlend} — the per-pixel blending function used during
 * mipmap generation. Vanilla's {@code generateMipmaps} still produces all mipmap
 * levels; we just improve the math inside each downsampling step.</p>
 *
 * <p>The improved algorithm uses alpha-weighted blending in linear color space
 * (instead of vanilla's gamma-corrected sRGB blend). This eliminates dark fringing
 * around cutout textures (grass, leaves) and preserves brightness in semi-transparent
 * regions.</p>
 *
 * <p>Anisotropic filtering (16x) is handled separately by
 * {@link team.visceral.organellium.impl.mixin.features.textures.pipeline.AbstractTextureMixin}.</p>
 */
@Mixin(MipmapGenerator.class)
// [DELTA] — Módulo TexturePipeline: hook de generación de mipmaps.
// Intercepta la generación de mipmaps de sprites para aplicar el pipeline
// (AF16 / filtro configurado). Estado: parcial — GPU mipmaps en revisión (F0).
public class MipmapHelperMixin {

    /**
     * @author coderbot
     * @reason replace the vanilla blending function with our improved function
     */
    @Overwrite
    private static int alphaBlend(int one, int two, int three, int four, boolean checkAlpha) {
        // First blend horizontally, then blend vertically.
        //
        // This works well for the case where our change is the most impactful (grass side overlays)
        return weightedAverageColor(weightedAverageColor(one, two), weightedAverageColor(three, four));
    }

    @Unique
    private static int weightedAverageColor(int one, int two) {
        int alphaOne = FastColor.ABGR32.alpha(one);
        int alphaTwo = FastColor.ABGR32.alpha(two);

        // In the case where the alpha values of the same, we can get by with an unweighted average.
        if (alphaOne == alphaTwo) {
            return averageRgb(one, two, alphaOne);
        }

        // If one of our pixels is fully transparent, ignore it.
        // We just take the value of the other pixel as-is. To compensate for not changing the color value, we
        // divide the alpha value by 4 instead of 2.
        if (alphaOne == 0) {
            return (two & 0x00FFFFFF) | ((alphaTwo >> 2) << 24);
        }

        if (alphaTwo == 0) {
            return (one & 0x00FFFFFF) | ((alphaOne >> 2) << 24);
        }

        // Use the alpha values to compute relative weights of each color.
        float scale = 1.0f / (alphaOne + alphaTwo);

        float relativeWeightOne = alphaOne * scale;
        float relativeWeightTwo = alphaTwo * scale;

        // Convert the color components into linear space, then multiply the corresponding weight.
        float oneR = ColorSRGB.srgbToLinear(FastColor.ABGR32.red(one)) * relativeWeightOne;
        float oneG = ColorSRGB.srgbToLinear(FastColor.ABGR32.green(one)) * relativeWeightOne;
        float oneB = ColorSRGB.srgbToLinear(FastColor.ABGR32.blue(one)) * relativeWeightOne;

        float twoR = ColorSRGB.srgbToLinear(FastColor.ABGR32.red(two)) * relativeWeightTwo;
        float twoG = ColorSRGB.srgbToLinear(FastColor.ABGR32.green(two)) * relativeWeightTwo;
        float twoB = ColorSRGB.srgbToLinear(FastColor.ABGR32.blue(two)) * relativeWeightTwo;

        // Combine the color components of each color
        float linearR = oneR + twoR;
        float linearG = oneG + twoG;
        float linearB = oneB + twoB;

        // Take the average alpha of both alpha values
        int averageAlpha = (alphaOne + alphaTwo) >> 1;

        // Convert to sRGB and pack the colors back into an integer.
        return ColorSRGB.linearToSrgb(linearR, linearG, linearB, averageAlpha);
    }

    // Computes a non-weighted average of the two sRGB colors in linear space, avoiding brightness losses.
    @Unique
    private static int averageRgb(int a, int b, int alpha) {
        float ar = ColorSRGB.srgbToLinear(FastColor.ABGR32.red(a));
        float ag = ColorSRGB.srgbToLinear(FastColor.ABGR32.green(a));
        float ab = ColorSRGB.srgbToLinear(FastColor.ABGR32.blue(a));

        float br = ColorSRGB.srgbToLinear(FastColor.ABGR32.red(b));
        float bg = ColorSRGB.srgbToLinear(FastColor.ABGR32.green(b));
        float bb = ColorSRGB.srgbToLinear(FastColor.ABGR32.blue(b));

        return ColorSRGB.linearToSrgb((ar + br) * 0.5f, (ag + bg) * 0.5f, (ab + bb) * 0.5f, alpha);
    }
}
