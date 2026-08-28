// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/mixin/features/textures/SpriteContentsInvoker.java
// Organellium module: neoforge
package team.visceral.organellium.impl.mixin.features.textures;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.SpriteContents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(SpriteContents.class)
public interface SpriteContentsInvoker {
    @Invoker
    void invokeUpload(int x, int y, int unpackSkipPixels, int unpackSkipRows, NativeImage[] images);
}