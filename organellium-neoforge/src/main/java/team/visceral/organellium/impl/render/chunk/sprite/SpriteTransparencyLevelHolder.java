// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.render.chunk.sprite;

import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;

public interface SpriteTransparencyLevelHolder {
    SpriteTransparencyLevel organellium$getTransparencyLevel();

    static SpriteTransparencyLevel getTransparencyLevel(TextureAtlasSprite sprite) {
        return getTransparencyLevel(sprite.contents());
    }

    static SpriteTransparencyLevel getTransparencyLevel(SpriteContents contents) {
        return ((SpriteTransparencyLevelHolder)contents).organellium$getTransparencyLevel();
    }
}
