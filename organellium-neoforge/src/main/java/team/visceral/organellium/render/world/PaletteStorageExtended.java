// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/world/PaletteStorageExtended.java
// Organellium module: neoforge
package team.visceral.organellium.render.world;

import net.minecraft.world.level.chunk.Palette;

public interface PaletteStorageExtended {
    <T> void sodium$unpack(T[] out, Palette<T> palette);
}
