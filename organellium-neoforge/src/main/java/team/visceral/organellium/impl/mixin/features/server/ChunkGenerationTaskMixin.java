// [DELTA] Organellium (2026-10-06) - Module: neoforge - E2 (mecanismo B)
package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.server.level.ChunkGenerationTask;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.impl.server.ChunkDispatchStats;

import java.util.concurrent.CompletableFuture;

/**
 * E2: estampa [B] (mensaje servido) y delimita la atribucion.
 *
 * <p>La cadena real (extract): el lambda dentro de
 * {@code worldgenMailbox.tell(message(...))} invoca
 * {@code task.runUntilWait()} en el hilo worldgen; ahi DENTRO corren
 * {@code scheduleLayer -> applyStep -> step.apply} INLINE. Por eso:</p>
 * <ul>
 *   <li>HEAD  = [B] "servido" (fin de la cola del sorter/mailbox).</li>
 *   <li>RETURN = fin de la atribucion (el paso inline ya ocurrio dentro).</li>
 * </ul>
 */
@Mixin(ChunkGenerationTask.class)
public abstract class ChunkGenerationTaskMixin {

    @Inject(method = "runUntilWait", at = @At("HEAD"))
    private void organellium$onServed(CallbackInfoReturnable<CompletableFuture<?>> cir) {
        ChunkDispatchStats.getInstance().onTaskServed((Object) this);
    }

    @Inject(method = "runUntilWait", at = @At("RETURN"))
    private void organellium$onExit(CallbackInfoReturnable<CompletableFuture<?>> cir) {
        ChunkDispatchStats.getInstance().onTaskExit();
    }

    // L1: ciclo de vida create/releaseClaim (contadores de tareas vivas).
    @Inject(method = "create", at = @At("RETURN"))
    private static void organellium$onCreate(CallbackInfoReturnable<ChunkGenerationTask> cir) {
        ChunkDispatchStats.getInstance().onTaskCreated(cir.getReturnValue());
    }

    @Inject(method = "releaseClaim", at = @At("RETURN"))
    private void organellium$onRelease(CallbackInfo ci) {
        ChunkDispatchStats.getInstance().onTaskReleased((Object) this);
    }

    @Inject(method = "markForCancellation", at = @At("RETURN"))
    private void organellium$onCancel(CallbackInfo ci) {
        ChunkDispatchStats.getInstance().onTaskCancelled((Object) this);
    }
}
