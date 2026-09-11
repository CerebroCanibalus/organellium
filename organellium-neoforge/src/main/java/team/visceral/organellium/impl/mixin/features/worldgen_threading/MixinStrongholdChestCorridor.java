// [DELTA] Organellium (2026-09-11) - Module: neoforge
// FASE 2.6.3 — StrongholdPieces.ChestCorridor.hasPlacedChest volatile (P1).
//
// Ported from C2ME c2me-fixes-worldgen-threading-issues/mixin/threading/MixinStrongholdGeneratorChestCorridor.java.
//
// Same pattern as PortalRoom.hasPlacedSpawner. See MixinStrongholdPortalRoom for details.
package team.visceral.organellium.impl.mixin.features.worldgen_threading;

import net.minecraft.world.level.levelgen.structure.structures.StrongholdPieces;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.concurrent.atomic.AtomicBoolean;

@Mixin(StrongholdPieces.ChestCorridor.class)
public abstract class MixinStrongholdChestCorridor {

    private final AtomicBoolean organellium$hasPlacedChestAtomic = new AtomicBoolean();

    @Redirect(method = "*", at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/levelgen/structure/structures/StrongholdPieces$ChestCorridor;hasPlacedChest:Z", opcode = org.objectweb.asm.Opcodes.GETFIELD))
    private boolean organellium$readHasPlacedChest(StrongholdPieces.ChestCorridor self) {
        return organellium$hasPlacedChestAtomic.get();
    }

    @Redirect(method = "*", at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/levelgen/structure/structures/StrongholdPieces$ChestCorridor;hasPlacedChest:Z", opcode = org.objectweb.asm.Opcodes.PUTFIELD))
    private void organellium$writeHasPlacedChest(StrongholdPieces.ChestCorridor self, boolean value) {
        organellium$hasPlacedChestAtomic.set(value);
    }
}
