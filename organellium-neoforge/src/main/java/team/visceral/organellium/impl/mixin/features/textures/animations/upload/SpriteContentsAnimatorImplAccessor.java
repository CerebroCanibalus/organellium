// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/mixin/features/textures/animations/upload/SpriteContentsAnimatorImplAccessor.java
// Organellium module: neoforge
package team.visceral.organellium.impl.mixin.features.textures.animations.upload;

import net.minecraft.client.renderer.texture.SpriteContents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(SpriteContents.Ticker.class)
public interface SpriteContentsAnimatorImplAccessor {
    @Accessor
    SpriteContents.AnimatedTexture getAnimationInfo();

    @Accessor("frame")
    int getFrameIndex();

    @Accessor("subFrame")
    int getFrameTicks();
}
