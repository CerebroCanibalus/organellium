// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/model/color/interop/ItemColorsExtended.java
// Organellium module: neoforge
package team.visceral.organellium.render.model.color.interop;

import net.minecraft.client.color.item.ItemColor;
import net.minecraft.world.item.ItemStack;

public interface ItemColorsExtended {
    ItemColor sodium$getColorProvider(ItemStack stack);
}
