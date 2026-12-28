// [DELTA] Organellium (2026-10-19) - F-SUN / C2: `bindOwnedTexture` y la marca `ORGANELLIUM_OWNED`.
// Motivo: `bindShaderTextures` pisa los slots sin textura GL con la textura BLANCA, y en un slot con
// una imagen ENTERA (la grilla de ocupacion, el campo de irradiancia) o con una imagen de PROFUNDIDAD
// (las cascadas del CSM del sol) eso llega como 0 o como otra cosa => la luz (o la sombra) se leia mal
// en silencio. Con la marca, esos slots no se pisan. Ver `SunShadow` y `OrganelliumField`.
package net.vulkanmod.vulkan.texture;

import com.mojang.blaze3d.systems.RenderSystem;
import net.vulkanmod.Initializer;
import net.vulkanmod.gl.GlTexture;
import net.vulkanmod.render.pipeline.RenderPipeline;
import net.vulkanmod.vulkan.shader.Pipeline;
import net.vulkanmod.vulkan.shader.SamplerTextureSlot;
import net.vulkanmod.vulkan.shader.descriptor.ImageDescriptor;

import java.nio.ByteBuffer;

public abstract class VTextureSelector {
    // [DELTA] LUMINA PERF (2026-12-21): 13 = el atlas de ESQUINAS del campo (Sampler12). (o_-)
    // [DELTA] MERMA (2026-12-23): 14 = atlas 1x1 promedio por sprite del lejano (slot 13). (o_-)
    public static final int SIZE = 14;

    private static final VulkanImage[] boundTextures = new VulkanImage[SIZE];

    private static final int[] levels = new int[SIZE];

    private static final VulkanImage whiteTexture = VulkanImage.createWhiteTexture();

    /**
     * [DELTA] C2-fix (2026-10-19): slots que ORGANELLIUM bindea a proposito.
     *
     * <p><b>Por que existe</b>: {@link #bindShaderTextures} recorre los samplers declarados por el
     * pipeline y, cuando NO hay textura GL en ese indice, los PISA con {@code whiteTexture}. Los slots
     * 5 (grilla de ocupacion) y 6 (campo de irradiancia) no tienen textura GL: la grilla y el campo
     * son imagenes ENTERAS ({@code R8G8B8A8_UINT}) que bindea Organellium una vez por frame. Con el
     * fallback a blanco, el shader del terreno leia una textura {@code UNORM} por un {@code usampler2D}
     * => lectura indefinida (0) => **el campo y la grilla llegaban como CERO**, sin ningun error.
     * Y se llama antes de CADA dibujo del terreno ({@code WorldRenderer:349,388,458,604,690}), asi que
     * el rebind de un frame no alcanzaba.
     *
     * <p><b>Por que el fallback condicional y no saltar por indice</b>: saltar "los slots >= 5" romperia
     * los pases de post que usan esos bindings para SUS texturas (sombras, radiance), que las bindean a
     * mano justo antes del dibujo: con la marca, esas siguen ganando (que es lo que quieren) y el
     * fallback solo actua cuando NO hay nada bindeado. (⌒‿⌒)
     */
    private static final boolean[] ORGANELLIUM_OWNED = new boolean[SIZE];

    /** Binds a slot whose owner is Organellium: `bindShaderTextures` no lo pisa con blanco. */
    public static void bindOwnedTexture(int i, VulkanImage texture) {
        bindTexture(i, texture);
        if (i >= 0 && i < SIZE) {
            ORGANELLIUM_OWNED[i] = true;
        }
    }

    private static int activeTexture = 0;

    public static void bindTexture(VulkanImage texture) {
        boundTextures[0] = texture;
    }

    public static void bindTexture(int i, VulkanImage texture) {
        if(i < 0 || i >= SIZE) {
            Initializer.LOGGER.error("On Texture binding: index {} out of range [0, {}]", i, SIZE - 1);
            return;
        }

        boundTextures[i] = texture;
        levels[i] = -1;
    }

    public static void bindImage(int i, VulkanImage texture, int level) {
        if(i < 0 || i > 7) {
            Initializer.LOGGER.error("On Texture binding: index {} out of range [0, {}]", i, SIZE - 1);
            return;
        }

        boundTextures[i] = texture;
        levels[i] = level;
    }

    public static void uploadSubTexture(int mipLevel, int width, int height, int xOffset, int yOffset, int unpackSkipRows, int unpackSkipPixels, int unpackRowLength, ByteBuffer buffer) {
        VulkanImage texture = boundTextures[activeTexture];

        if (texture == null)
            throw new NullPointerException("Texture is null at index: " + activeTexture);

        texture.uploadSubTextureAsync(mipLevel, width, height, xOffset, yOffset, unpackSkipRows, unpackSkipPixels, unpackRowLength, buffer);
    }

    public static int getTextureIdx(String name) {
        return SamplerTextureSlot.getTextureIdx(name);
    }

    public static void bindShaderTextures(RenderPipeline renderPipeline) {
        Pipeline pipeline = (Pipeline) renderPipeline;
        var imageDescriptors = pipeline.getImageDescriptors();

        for (ImageDescriptor state : imageDescriptors) {
            // [DELTA] F-SUN (2026-10-19): un slot de Organellium NO se pisa con la textura GL. Antes
            // solo se protegia la rama `else` (el fallback a blanco): si en ese slot habia una textura
            // GL, esta la machacaba. Las CASCADAS del CSM (slots 7/8/9) son imagenes de profundidad
            // del vendor y las bindea Organellium a proposito => si el rebind las pisa, el shader lee
            // otra cosa (o una textura UNORM) => sombra rota o negra.
            if (state.imageIdx >= 0 && state.imageIdx < SIZE && ORGANELLIUM_OWNED[state.imageIdx]) {
                continue;
            }
            final int shaderTexture = RenderSystem.getShaderTexture(state.imageIdx);

            GlTexture texture = GlTexture.getTexture(shaderTexture);

            if (texture != null && texture.getVulkanImage() != null) {
                VTextureSelector.bindTexture(state.imageIdx, texture.getVulkanImage());
            }
            else if (state.imageIdx < 0 || state.imageIdx >= SIZE || !ORGANELLIUM_OWNED[state.imageIdx]) {
                // [DELTA] C2-fix: el fallback a blanco SOLO si el slot no tiene dueno explicito. Ver
                // ORGANELLIUM_OWNED: pisar el campo/la grilla con una textura UNORM los volvia CERO.
                VTextureSelector.bindTexture(state.imageIdx, whiteTexture);
            }
        }
    }

    public static VulkanImage getImage(int i) {
        return boundTextures[i];
    }

    public static void setLightTexture(VulkanImage texture) {
        boundTextures[2] = texture;
    }

    public static void setOverlayTexture(VulkanImage texture) {
        boundTextures[1] = texture;
    }

    public static void setActiveTexture(int activeTexture) {
        if(activeTexture < 0 || activeTexture >= SIZE) {
            Initializer.LOGGER.error(String.format("On Texture binding: index %d out of range [0, %d]", activeTexture, SIZE - 1));
        }

        VTextureSelector.activeTexture = activeTexture;
    }

    public static VulkanImage getBoundTexture(int i) { return boundTextures[i]; }

    public static VulkanImage getWhiteTexture() { return whiteTexture; }
}
