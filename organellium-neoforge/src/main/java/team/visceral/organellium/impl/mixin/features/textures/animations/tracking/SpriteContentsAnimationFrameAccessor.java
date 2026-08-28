// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/mixin/features/textures/animations/tracking/SpriteContentsAnimationFrameAccessor.java
// Organellium module: neoforge
package team.visceral.organellium.impl.mixin.features.textures.animations.tracking;

import net.minecraft.client.renderer.texture.SpriteContents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(SpriteContents.FrameInfo.class)
public interface SpriteContentsAnimationFrameAccessor {
    @Accessor("time")
    int getTime();
}
