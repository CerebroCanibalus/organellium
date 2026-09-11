// [DELTA] Organellium (2026-09-11) - Module: neoforge
// FASE 2.6.3 — NetherFortressPieces.StartPiece list thread-safety (P1).
//
// Ported from C2ME c2me-fixes-worldgen-threading-issues/mixin/threading/MixinNetherFortressGeneratorStart.java.
// C2ME name: NetherFortressGenerator.Start. Mojang: NetherFortressPieces.StartPiece.
//
// Bug vanilla: StartPiece.availableBridgePieces and availableCastlePieces are ArrayList.
// When Cytoplasm parallelizes structure generation, two workers can race on these lists
// during pickPiece() → CME or index corruption.
//
// Innovation: We use @Shadow + @Mutable on the public fields to wrap the lists with
// Collections.synchronizedList at construction (via @Inject TAIL). pendingChildren is
// final in MC 1.21.1, so we leave it as-is (it's only appended during construction
// by the calling piece, not modified in racing paths).
package team.visceral.organellium.impl.mixin.features.worldgen_threading;

import net.minecraft.world.level.levelgen.structure.structures.NetherFortressPieces;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.impl.server.EngineConfig;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@Mixin(NetherFortressPieces.StartPiece.class)
public abstract class MixinNetherFortressStartPiece {

    @Mutable
    @Shadow
    public List<Object> availableBridgePieces;

    @Mutable
    @Shadow
    public List<Object> availableCastlePieces;

    /**
     * Wrap the vanilla ArrayLists with synchronizedList variants at construction time.
     * Only when motor is enabled (otherwise vanilla behavior is preserved exactly).
     *
     * <p>PieceWeight is package-private but Object reference bypasses the access check
     * because the @Shadow annotation generates the accessor in the target class's package
     * context. We use {@code List<Object>} here and cast back at access time.</p>
     */
    @Inject(method = "<init>", at = @At("TAIL"))
    private void organellium$wrapListsForParallel(CallbackInfo ci) {
        if (!EngineConfig.motorEnabled()) {
            return;
        }
        if (this.availableBridgePieces != null
                && !(this.availableBridgePieces.getClass().getName().contains("Synchronized"))) {
            this.availableBridgePieces = Collections.synchronizedList(new ArrayList<>(this.availableBridgePieces));
        }
        if (this.availableCastlePieces != null
                && !(this.availableCastlePieces.getClass().getName().contains("Synchronized"))) {
            this.availableCastlePieces = Collections.synchronizedList(new ArrayList<>(this.availableCastlePieces));
        }
    }
}
