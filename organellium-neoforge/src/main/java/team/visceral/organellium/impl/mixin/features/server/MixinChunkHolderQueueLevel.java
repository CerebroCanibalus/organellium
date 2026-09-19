// [DELTA] Organellium (2026-09-19) - Module: neoforge - ADR 0006 paso 2d
//
// ADR 0006 paso 2d — Override `ChunkHolder.getQueueLevel()` para boost de
// prioridad cuando hay un `currentSyncLoad` (patron C2ME).
//
// El `ChunkTaskPriorityQueueSorter` de vanilla ordena tasks por nivel:
// menor = primero. Si bajamos el `queueLevel` de chunks cercanos al
// `currentSyncLoad`, vanilla los procesa antes. Esto destraba al server
// thread mas rapido cuando esta esperando un chunk.
//
// Sin sobrescribir `runGenerationTasks`. Sin pool. Sin deadlock.
// El boost es read-only sobre el estado de vanilla (no modifica el
// `queueLevel` real, solo lo reporta diferente al sorter).

package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.impl.server.scheduler.OrganelliumSchedulingOwner;

@Mixin(ChunkHolder.class)
public abstract class MixinChunkHolderQueueLevel {

    @Shadow
    public abstract int getQueueLevel();

    /**
     * Boost de prioridad por `currentSyncLoad`. Si hay un sync load activo y
     * el chunk esta en radio 1 (Chebyshev <= 8), devolvemos la distancia al
     * sync load (que es menor que el queueLevel real = mayor prioridad).
     *
     * Patron C2ME `SchedulingManager.getPriority`:
     *   return Math.min(fromLevel, fromSyncLoad);
     *
     * Usamos @At("RETURN") para tener acceso al valor de retorno original.
     */
    @Inject(method = "getQueueLevel", at = @At("RETURN"), cancellable = true)
    private void organellium$boostForSyncLoad(CallbackInfoReturnable<Integer> cir) {
        ChunkPos sync = OrganelliumSchedulingOwner.getInstance().getCurrentSyncLoad();
        if (sync == null) return;
        ChunkHolder self = (ChunkHolder) (Object) this;
        ChunkPos pos = self.getPos();
        int chebyshev = Math.max(Math.abs(pos.x - sync.x), Math.abs(pos.z - sync.z));
        if (chebyshev > 8) return;
        int realQueueLevel = cir.getReturnValue();
        int boosted = Math.min(realQueueLevel, chebyshev);
        cir.setReturnValue(boosted);
    }
}
