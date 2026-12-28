// [DELTA] MERMA (2026-12-23) - Module: neoforge
//
// ATLAS 1x1 POR SPRITE para el lejano (F4 restante): el color promedio de cada sprite se
// calcula UNA vez en CPU al cargar el atlas y se guarda en una textura RGBA8 del MISMO tamano
// (cada rectangulo de sprite relleno de su promedio). El fragment shader lee UN texel en el
// centro del sprite en vez de 4 tomas por fragmento. Si el flag esta OFF o falla, el shader cae
// al promedio de 4 tomas (bandera en ExternalLodRenderParams.x). (o_-)
package net.vulkanmod.api;

import com.mojang.blaze3d.platform.NativeImage;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import team.visceral.organellium.glue.config.OrganelliumFlags;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT;

public final class AtlasPromedioLod {

    /** Indice en el selector de texturas (VTextureSelector.SIZE = 14). (o_-) */
    public static final int SLOT = 13;
    private static final boolean HABILITADO =
            OrganelliumFlags.getBoolean("organellium.merma.atlasProm", true);

    private static VulkanImage imagen;
    private static VulkanImage origen;
    private static boolean fallo;

    private AtlasPromedioLod() {
    }

    /** Asegura la textura del atlas promediado para este atlas; true si queda bindeada. (o_-) */
    public static boolean asegurar(TextureAtlas atlas, VulkanImage atlasImage) {
        if (!HABILITADO || fallo || atlas == null || atlasImage == null) {
            return false;
        }
        try {
            if (imagen != null && origen == atlasImage) {
                VTextureSelector.bindOwnedTexture(SLOT, imagen);
                return true;
            }
            long t0 = System.nanoTime();
            int[] dim = new int[2];
            ByteBuffer datos = construir(atlas, dim);
            if (datos == null || dim[0] <= 0 || dim[1] <= 0) {
                fallo = true;
                return false;
            }
            if (imagen != null) {
                try {
                    imagen.free();
                } catch (Throwable ignored) {
                    // la imagen vieja no bloquea el rebuild. (o_-)
                }
            }
            imagen = VulkanImage.builder(dim[0], dim[1])
                    .setFormat(VulkanImage.DefaultFormat)
                    .setUsage(VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
                    .setLinearFiltering(false)
                    .setClamp(false)
                    .createVulkanImage();
            imagen.uploadSubTextureAsync(0, dim[0], dim[1], 0, 0, 0, 0, dim[0], datos);
            VTextureSelector.bindOwnedTexture(SLOT, imagen);
            origen = atlasImage;
            Initializer.LOGGER.info("[merma] atlas promedio {}x{} listo (sprites={}, {} ms)",
                    dim[0], dim[1], atlas.getTextures().size(),
                    (System.nanoTime() - t0) / 1_000_000L);
            return true;
        } catch (Throwable t) {
            fallo = true;
            Initializer.LOGGER.error("[merma] atlas promedio fallo; se queda el promedio de 4 tomas",
                    t);
            return false;
        }
    }

    /** Construye el buffer RGBA8 del atlas promediado; dim[0]/dim[1] = tamano REAL del atlas. (o_-) */
    static ByteBuffer construir(TextureAtlas atlas, int[] dim) {
        int w = 0;
        int h = 0;
        for (TextureAtlasSprite s : atlas.getTextures().values()) {
            if (s == null || s.contents() == null) {
                continue;
            }
            int sw = s.contents().width();
            int sh = s.contents().height();
            if (s.getX() + sw > w) {
                w = s.getX() + sw;
            }
            if (s.getY() + sh > h) {
                h = s.getY() + sh;
            }
            // dimensiones normalizadas del atlas: u1 = (x + w) / anchoAtlas. (o_-)
            if (s.getU1() > 0.0f && s.getX() + sw > 0) {
                int cand = Math.round((s.getX() + sw) / s.getU1());
                if (cand > w) {
                    w = cand;
                }
            }
            if (s.getV1() > 0.0f && s.getY() + sh > 0) {
                int cand = Math.round((s.getY() + sh) / s.getV1());
                if (cand > h) {
                    h = cand;
                }
            }
        }
        if (w <= 0 || h <= 0 || w > 8192 || h > 8192) {
            return null;
        }
        if (dim != null) {
            dim[0] = w;
            dim[1] = h;
        }
        ByteBuffer buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (TextureAtlasSprite s : atlas.getTextures().values()) {
            if (s == null || s.contents() == null) {
                continue;
            }
            int rgb;
            try {
                rgb = promedioDeSprite(s.contents());
            } catch (Throwable t) {
                continue;
            }
            rellenarRect(buf, w, s.getX(), s.getY(), s.contents().width(),
                    s.contents().height(), rgb);
        }
        return buf;
    }

    /** Promedio RGB (ponderado por alfa) de la PRIMERA FRAME del sprite; R en byte bajo. (o_-) */
    static int promedioDeSprite(SpriteContents c) {
        NativeImage img = c.getOriginalImage();
        if (img == null || img.format() != NativeImage.Format.RGBA) {
            return 0xFFFFFF;
        }
        int fw = Math.min(c.width(), img.getWidth());
        int fh = Math.min(c.height(), img.getHeight());
        int stride = img.getWidth();
        int[] px = img.getPixelsRGBA();
        long sr = 0;
        long sg = 0;
        long sb = 0;
        long peso = 0;
        for (int y = 0; y < fh; y++) {
            int base = y * stride;
            for (int x = 0; x < fw; x++) {
                int p = px[base + x];
                int a = (p >>> 24) & 0xFF;
                sr += (long) (p & 0xFF) * a;
                sg += (long) ((p >>> 8) & 0xFF) * a;
                sb += (long) ((p >>> 16) & 0xFF) * a;
                peso += a;
            }
        }
        return promedioRgb(sr, sg, sb, peso);
    }

    /** Puro y testeable: promedio RGB con R en byte bajo (o 0 si todo es transparente). (o_-) */
    public static int promedioRgb(long sr, long sg, long sb, long peso) {
        if (peso <= 0) {
            return 0;
        }
        int r = (int) Math.min(255, sr / peso);
        int g = (int) Math.min(255, sg / peso);
        int b = (int) Math.min(255, sb / peso);
        return (r & 0xFF) | ((g & 0xFF) << 8) | ((b & 0xFF) << 16);
    }

    /** Rellena el rectangulo del sprite en el buffer RGBA8 con su color promedio. (o_-) */
    public static void rellenarRect(ByteBuffer dst, int anchoDst, int ox, int oy, int sw, int sh,
                                    int rgb) {
        byte r = (byte) (rgb & 0xFF);
        byte g = (byte) ((rgb >>> 8) & 0xFF);
        byte b = (byte) ((rgb >>> 16) & 0xFF);
        for (int y = 0; y < sh; y++) {
            int base = ((oy + y) * anchoDst + ox) * 4;
            for (int x = 0; x < sw; x++) {
                int i = base + x * 4;
                dst.put(i, r);
                dst.put(i + 1, g);
                dst.put(i + 2, b);
                dst.put(i + 3, (byte) 0xFF);
            }
        }
    }

    public static boolean activo() {
        return HABILITADO && !fallo && imagen != null;
    }
}
