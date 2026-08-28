// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/mixin/features/textures/NativeImageAccessor.java
// Organellium module: neoforge
package team.visceral.organellium.impl.mixin.features.textures;

import com.mojang.blaze3d.platform.NativeImage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(NativeImage.class)
public interface NativeImageAccessor {
    @Accessor("pixels")
    long getPointer();
}
