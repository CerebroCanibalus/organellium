package team.visceral.organellium.impl.mixin.features.textures.mipmaps;

import team.visceral.organellium.impl.render.texture.pipeline.TexturePipelineConfig;
import team.visceral.organellium.impl.util.color.ColorSRGB;
import net.minecraft.client.renderer.texture.MipmapGenerator;
import net.minecraft.util.FastColor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;

/**
 * Implements a significantly enhanced mipmap downsampling filter, with optional
 * GPU-accelerated mipmap generation.
 *
 * <p>When the {@link TexturePipelineConfig texture pipeline} is <b>enabled</b>,
 * CPU-side mipmap computation is skipped entirely — only the base level is passed
 * through. The GPU generates mipmaps via {@code glGenerateMipmap} and applies
 * anisotropic filtering.</p>
 *
 * <p>When the texture pipeline is <b>disabled</b>, the existing improved bilinear
 * filter is used (alpha-weighted blending in linear space, ported from Iris).</p>
 *
 * <p>The improved algorithm combines ideas from vanilla Minecraft (linear color
 * spaces instead of sRGB for blending) with ideas from OptiFine (alpha weighting
 * in downsampling) to produce minimal visual artifacts.</p>
 */
@Mixin(MipmapGenerator.class)
public class MipmapHelperMixin {

    /**
     * @author Organellium
     * @reason When the texture pipeline is enabled, skip CPU mipmap generation
     *         entirely — the GPU handles it via glGenerateMipmap.
     *         When disabled, fall through to the improved alphaBlend below.
     */
    @Overwrite
    public static int[][] generateMipmaps(int[][] mipmapData, int width, int height, int levels) {
        if (TexturePipelineConfig.gpuMipmaps()) {
            // Return only the base level — GPU will generate the rest
            return new int[][] { mipmapData[0] };
        }
        // Vanilla path: populate remaining levels via the improved alphaBlend below
        // (Minecraft's generateMipmaps calls alphaBlend internally)
        return vanillaGenerateMipmaps(mipmapData, width, height, levels);
    }

    /**
     * Replica of vanilla {@link MipmapGenerator#generateMipmaps} logic,
     * which calls our overridden {@link #alphaBlend} for improved quality.
     */
    @Unique
    private static int[][] vanillaGenerateMipmaps(int[][] mipmapData, int width, int height, int levels) {
        for (int i = 1; i <= levels; ++i) {
            int w = width >> i;
            int h = height >> i;
            int[] prev = mipmapData[i - 1];
            int[] cur = new int[w * h];
            mipmapData[i] = cur;

            int idx = 0;
            boolean checkAlpha = false;
            for (int y = 0; y < h; ++y) {
                for (int x = 0; x < w; ++x) {
                    int one = prev[(y * 2) * (w * 2) + (x * 2)];
                    int two = prev[(y * 2) * (w * 2) + (x * 2 + 1)];
                    int three = prev[(y * 2 + 1) * (w * 2) + (x * 2)];
                    int four = prev[(y * 2 + 1) * (w * 2) + (x * 2 + 1)];
                    cur[idx++] = alphaBlend(one, two, three, four, checkAlpha);
                }
            }
        }
        return mipmapData;
    }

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
