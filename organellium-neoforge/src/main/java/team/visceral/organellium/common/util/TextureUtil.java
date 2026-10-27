// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.common.util;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;

public class TextureUtil {

    /**
     * Returns the GL texture ID of the lightmap texture.
     *
     * <p>{@link RenderSystem#getShaderTexture(int)} can return stale values in 1.21.1 because
     * vanilla's pipeline may overwrite the texture slot between {@code turnOnLightLayer()} and
     * the chunk shader setup.  We look up the {@code LightTexture.lightTexture} field directly
     * (made accessible via access transformer in {@code accesstransformer.cfg}).</p>
     *
     * @return the OpenGL texture object handle of the light map, or -1 if unavailable
     */
    public static int getLightTextureId() {
        var mc = Minecraft.getInstance();
        if (mc == null || mc.gameRenderer == null) return -1;

        var lightTex = mc.gameRenderer.lightTexture();
        if (lightTex == null) return -1;

        // LightTexture.lightTexture is the DynamicTexture field, made public via AT.
        return lightTex.lightTexture.getId();
    }

    /**
     * NOTE: Must be called while a RenderLayer is active.
     */
    public static int getBlockTextureId() {
        return RenderSystem.getShaderTexture(0);
    }
}
