package team.visceral.organellium.compat.sodium.client.render.texture;

import net.minecraft.client.renderer.texture.TextureAtlasSprite;

/**
 * @deprecated use {@link team.visceral.organellium.impl.render.texture.SpriteUtil} instead
 */
@Deprecated
public class SpriteUtil {
    public static void markSpriteActive(TextureAtlasSprite sprite) {
        team.visceral.organellium.impl.render.texture.SpriteUtil.markSpriteActive(sprite);
    }
}
