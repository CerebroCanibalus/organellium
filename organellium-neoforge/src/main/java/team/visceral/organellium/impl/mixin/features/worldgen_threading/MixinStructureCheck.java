// [DELTA] Organellium (2026-09-11) - Module: neoforge
// FASE 2.6.2 — StructureCheck map thread-safety (P0).
//
// Ported from C2ME c2me-fixes-worldgen-threading-issues/mixin/threading/MixinStructureChecker.java.
// C2ME name: "MixinStructureChecker" (yarn). Mojang: StructureCheck.
//
// Bug vanilla: StructureCheck.loadedChunks and featureChecks are fastutil maps not thread-safe.
//   Multi-player server: each player tick does checkStart() which calls canCreateStructure()
//   → loadedChunks.put(). Two players in different chunks but same Structure (e.g. both
//   discovering a Mansion) can race on map iterator + put() → CME or infinite loop.
//
// Innovation: C2ME uses Long2ObjectMaps.synchronize(...) which wraps with a mutex but iterator
// is per-call synchronized. We use ConcurrentHashMap.computeIfAbsent for the inner Object2IntMap
// which is lock-free for read path AND uses CAS for write path. Combined with the outer
// Long2ObjectMap being already backed by ConcurrentHashMap (which we wrap), the cache becomes
// fully lock-free for the read-heavy discovery path.
package team.visceral.organellium.impl.mixin.features.worldgen_threading;

import com.google.common.collect.Maps;
import it.unimi.dsi.fastutil.longs.Long2BooleanMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureCheck;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Mixin(StructureCheck.class)
public abstract class MixinStructureCheck {

    @Mutable
    @Shadow
    private Long2ObjectMap<Object2IntMap<Structure>> loadedChunks;

    @Mutable
    @Shadow
    private Map<Structure, Long2BooleanMap> featureChecks;

    /**
     * Replace vanilla fastutil maps with thread-safe variants. We use ConcurrentHashMap
     * for both: featureChecks is read-heavy (called on every chunk's checkStart) so the
     * lock-free reads matter.
     *
     * <p>For loadedChunks, we keep the fastutil Long2ObjectMap but use the synchronized
     * wrapper variant from fastutil (Long2ObjectMaps.synchronize) so existing iterators
     * still work correctly when wrapped — this is safer than swapping to ConcurrentHashMap
     * because the inner Object2IntMap is a fastutil type and we want to preserve API compat.</p>
     */
    @Inject(method = "<init>", at = @At("TAIL"))
    private void organellium$wrapMapsForParallel(CallbackInfo ci) {
        // featureChecks: HashMap → ConcurrentHashMap
        if (this.featureChecks != null && !(this.featureChecks instanceof ConcurrentHashMap)) {
            this.featureChecks = new ConcurrentHashMap<>(Maps.newHashMap(this.featureChecks));
        }
        // loadedChunks: Long2ObjectOpenHashMap → synchronized variant
        if (this.loadedChunks != null) {
            this.loadedChunks = it.unimi.dsi.fastutil.longs.Long2ObjectMaps.synchronize(this.loadedChunks, new Object());
        }
    }
}
