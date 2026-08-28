// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/mixin/features/textures/animations/upload/SpriteContentsAccessor.java
// Organellium module: neoforge
package team.visceral.organellium.impl.mixin.features.textures.animations.upload;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.SpriteContents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(SpriteContents.class)
public interface SpriteContentsAccessor {
    @Accessor("byMipLevel")
    NativeImage[] getImages();
}
