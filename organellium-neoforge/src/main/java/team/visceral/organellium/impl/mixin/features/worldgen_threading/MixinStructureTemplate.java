// [DELTA] Organellium (2026-09-11) - Module: neoforge
// FASE 2.6.2 — StructureTemplate list thread-safety (P0).
//
// Ported from C2ME c2me-fixes-worldgen-threading-issues/mixin/threading/MixinStructure.java.
// C2ME name: "MixinStructure" (yarn mapping). Mojang: StructureTemplate.
//
// Bug vanilla: StructureTemplate.palettes and entityInfoList are ArrayList, not thread-safe.
//   When Cytoplasm parallelizes chunks that share the same StructureTemplate (template cache,
//   e.g. villages, bastions, trial chambers), two workers can race on add() → CME or element loss.
//
// Innovation: we use CopyOnWriteArrayList for palettes (read-heavy path: template lookups during
// chunk rendering happen way more often than template fills) and synchronizedList for entityInfoList
// (write-balanced: entities are added during fillFromWorld and read during placeInChunk).
// This gives lock-free reads in the rendering hot path.
package team.visceral.organellium.impl.mixin.features.worldgen_threading;

import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

@Mixin(StructureTemplate.class)
public abstract class MixinStructureTemplate {

    @Shadow
    @Mutable
    private List<StructureTemplate.Palette> palettes;

    @Shadow
    @Mutable
    private List<StructureTemplate.StructureEntityInfo> entityInfoList;

    /**
     * Replaces the vanilla {@code ArrayList} with thread-safe variants at construction.
     * Only invoked when motor is enabled (otherwise vanilla behavior is preserved exactly).
     *
     * <p>{@code palettes} → {@code CopyOnWriteArrayList}: the structure lookup path
     * (rendering, save) reads the list far more often than it writes (fill from world).
     * CopyOnWriteArrayList gives lock-free reads at the cost of write copying.</p>
     *
     * <p>{@code entityInfoList} → {@code Collections.synchronizedList}: write-balanced
     * (entities added during fillFromWorld and read during placeInChunk), so the
     * synchronized write/read cost is acceptable.</p>
     */
    @Inject(method = "<init>", at = @At("TAIL"))
    private void organellium$wrapListsForParallel(CallbackInfo ci) {
        if (this.palettes != null && !(this.palettes instanceof CopyOnWriteArrayList)) {
            // Preserve current contents in the wrapper.
            List<StructureTemplate.Palette> copy = new CopyOnWriteArrayList<>(this.palettes);
            this.palettes = copy;
        }
        if (this.entityInfoList != null && !(this.entityInfoList.getClass().getName().contains("Synchronized"))) {
            List<StructureTemplate.StructureEntityInfo> copy = Collections.synchronizedList(new ArrayList<>(this.entityInfoList));
            this.entityInfoList = copy;
        }
    }
}
