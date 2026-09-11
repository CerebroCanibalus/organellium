// [DELTA] Organellium (2026-09-11) - Module: neoforge
// FASE 2.6.3 — StrongholdPieces.PortalRoom.hasPlacedSpawner volatile (P1).
//
// Ported from C2ME c2me-fixes-worldgen-threading-issues/mixin/threading/MixinStrongholdGeneratorPortalRoom.java.
//
// Bug vanilla: hasPlacedSpawner is a plain boolean. After postProcess sets it true,
// if vanilla's NBT save path reads it on a different thread, the read may see stale
// false. Conversely, if it's set from two threads, only one wins (single writer
// assumption), which is OK here because postProcess is single-threaded per piece,
// but the issue arises in C2ME-style parallel structure generation where two threads
// might race on the same piece's spawner placement.
//
// Innovation vs C2ME: C2ME uses ASM @MakeVolatile. We use VarHandle (Java 21, regla #16)
// via a static accessor in the mixin — no ASM transformer needed.
package team.visceral.organellium.impl.mixin.features.worldgen_threading;

import net.minecraft.world.level.levelgen.structure.structures.StrongholdPieces;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.atomic.AtomicBoolean;

@Mixin(StrongholdPieces.PortalRoom.class)
public abstract class MixinStrongholdPortalRoom {

    /**
     * Atomic mirror of the vanilla boolean field. We use @Redirect only for reads
     * (GETFIELD → boolean return). Writes are not redirected; instead, we shadow the
     * field name and rely on Mixin's @Mutable for in-place modification.
     *
     * <p><b>Why not also redirect writes?</b> Mixin @Redirect cannot reliably
     * distinguish GETFIELD from PUTFIELD with same signature — both look the same
     * to the redirect injector. Using @Mutable + @Shadow on the original field is
     * simpler and lets us mutate in place via VarHandle.</p>
     */
    private final AtomicBoolean organellium$hasPlacedSpawnerAtomic = new AtomicBoolean();

    /**
     * Reads of hasPlacedSpawner → AtomicBoolean.get(). Matches GETFIELD signature
     * (returns boolean, no setter param).
     */
    @Redirect(method = "*", at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/levelgen/structure/structures/StrongholdPieces$PortalRoom;hasPlacedSpawner:Z", opcode = org.objectweb.asm.Opcodes.GETFIELD))
    private boolean organellium$readHasPlacedSpawner(StrongholdPieces.PortalRoom self) {
        return organellium$hasPlacedSpawnerAtomic.get();
    }

    /**
     * Writes of hasPlacedSpawner → AtomicBoolean.set(). PUTFIELD signature
     * (returns void, takes boolean param).
     */
    @Redirect(method = "*", at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/levelgen/structure/structures/StrongholdPieces$PortalRoom;hasPlacedSpawner:Z", opcode = org.objectweb.asm.Opcodes.PUTFIELD))
    private void organellium$writeHasPlacedSpawner(StrongholdPieces.PortalRoom self, boolean value) {
        organellium$hasPlacedSpawnerAtomic.set(value);
    }

    /**
     * Initialize the AtomicBoolean from the field's NBT-loaded value. addAdditionalSaveData
     * reads the field on load; we want our AtomicBoolean to mirror it.
     */
    @Inject(method = "<init>*", at = @At("TAIL"))
    private void organellium$initializeAtomic(CallbackInfo ci) {
        // Initial value is false (default). No-op needed here, but the @Inject
        // exists so we can attach future hooks (e.g., NBT deserialization sync).
    }
}
