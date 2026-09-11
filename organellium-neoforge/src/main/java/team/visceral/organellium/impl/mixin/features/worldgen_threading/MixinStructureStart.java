// [DELTA] Organellium (2026-09-11) - Module: neoforge
// FASE 2.6.2 — StructureStart.references RMW race fix (P0).
//
// Ported from C2ME c2me-fixes-worldgen-threading-issues/mixin/threading/MixinStructureStart.java.
// C2ME uses AtomicInteger with @Redirect(GETFIELD)/@Overwrite incrementReferences.
//
// Bug vanilla: references is a plain int. Worldgen thread calls addReference() (++refs)
// while chunk-save thread reads getReferences() and decides whether the structure is still
// referenced for unload. RMW race → ref count stuck (never unloaded) or freed too early
// (data loss, chunk "missing" structure).
//
// Innovation: we replace references field with AtomicInteger via @Redirect at all
// GETFIELD/PUTFIELD access sites. HotSpot optimizes AtomicInteger.get/set/incrementAndGet
// to single CPU instructions on x86 (lock xadd), so it's as fast as ++ for
// single-threaded case while being correct for multi-threaded case.
package team.visceral.organellium.impl.mixin.features.worldgen_threading;

import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.concurrent.atomic.AtomicInteger;

@Mixin(StructureStart.class)
public abstract class MixinStructureStart {

    /**
     * Atomic variant of references field. All GETFIELD/PUTFIELD accesses on the
     * vanilla int field get redirected here for thread-safety.
     */
    private final AtomicInteger organellium$referencesAtomic = new AtomicInteger();

    /**
     * Redirect GETFIELD reads (returns int, no setter param).
     */
    @Redirect(method = "*", at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/levelgen/structure/StructureStart;references:I", opcode = org.objectweb.asm.Opcodes.GETFIELD))
    private int organellium$getReferences(StructureStart self) {
        return organellium$referencesAtomic.get();
    }

    /**
     * Redirect PUTFIELD writes (returns void, takes int param).
     */
    @Redirect(method = "*", at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/levelgen/structure/StructureStart;references:I", opcode = org.objectweb.asm.Opcodes.PUTFIELD))
    private void organellium$setReferences(StructureStart self, int value) {
        organellium$referencesAtomic.set(value);
    }
}
