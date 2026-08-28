// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.tags;

import team.visceral.organellium.impl.Organellium;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.material.Fluid;

public class OrganelliumTags {
    public static final TagKey<Fluid> RENDERS_WITH_VANILLA = TagKey.create(Registries.FLUID, ResourceLocation.fromNamespaceAndPath(Organellium.MODID, "is_vanilla_rendered_fluid"));
}
