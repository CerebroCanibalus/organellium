// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/mixin/features/textures/animations/tracking/SpriteContentsAnimationAccessor.java
// Organellium module: neoforge
package team.visceral.organellium.impl.mixin.features.textures.animations.tracking;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;
import net.minecraft.client.renderer.texture.SpriteContents;

@Mixin(SpriteContents.AnimatedTexture.class)
public interface SpriteContentsAnimationAccessor {
    @Accessor("frames")
    List<SpriteContents.FrameInfo> getFrames();
}
