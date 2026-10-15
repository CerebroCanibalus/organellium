// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.mixin.core.postprocess;

import team.visceral.organellium.render.world.WorldSlice;
import team.visceral.organellium.render.world.cloned.ClonedChunkSection;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(value = { WorldSlice.class, ClonedChunkSection.class }, remap = false)
public class PostprocessorMixin {
}
