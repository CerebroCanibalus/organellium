package team.visceral.organellium.impl.mixin.core.postprocess;

import team.visceral.organellium.impl.world.WorldSlice;
import team.visceral.organellium.impl.world.cloned.ClonedChunkSection;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(value = { WorldSlice.class, ClonedChunkSection.class }, remap = false)
public class PostprocessorMixin {
}
