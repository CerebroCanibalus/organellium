// [DELTA] Organellium (2026-10-06) - Module: neoforge - E2 (mecanismo B)
package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.ChunkMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.impl.server.ChunkDispatchStats;

import java.util.concurrent.CompletableFuture;

/**
 * E2: estampa [A] en el enqueue de la tarea de generacion.
 *
 * <p>Via real (extract ChunkMap:655): {@code runGenerationTask} hace
 * {@code worldgenMailbox.tell(message(pos, ...))} — el ENTRY de este metodo es
 * el momento "tarea lista, a punto de entrar a la cola del sorter". Se registra
 * tanto el dispatch inicial ({@code runGenerationTasks}) como cada resume
 * ({@code future.thenRun(() -> runGenerationTask(task))}).</p>
 *
 * <p><b>L1 (muro de luz, 2026-10-07): liberacion sincrona de canceladas.</b>
 * Vanilla despacha TODO por el sorter con {@code holder::getQueueLevel} como
 * prioridad. Las tareas viejas reemplazadas (rescheduleChunkTask) se cancelan
 * con {@code markForCancellation} y su re-drive entra al bucket de queueLevel
 * 42+ (chunk completado, nivel subido) — el sorter drena ASCENDENTE, asi que
 * ese bucket se starvea mientras exista trabajo de nivel 33 = TODO el pregen.
 * Resultado medido: ~97% de canceladas sin releaseClaim -> generationRefCount
 * varado -> processUnloads salta todo (pUnl=0) -> chunks/luz O(area) -> heap
 * al techo -> OOM en radio 64. Fix: las canceladas corren runUntilWait()
 * SINCOLA en el calling thread (cancelado = solo drena futures y libera;
 * nunca agenda capas nuevas) y no entran al sorter. Kill-switch:
 * {@code organellium.pregen.syncRelease}.</p>
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapDispatchMixin {

    /** L1: kill-switch de la liberacion sincrona (default OFF). */
    @Unique
    private static final boolean SYNC_RELEASE =
            Boolean.getBoolean("organellium.pregen.syncRelease");

    @Shadow
    private void runGenerationTask(ChunkGenerationTask task) {
        throw new AssertionError();
    }

    @Inject(method = "runGenerationTask", at = @At("HEAD"), cancellable = true)
    private void organellium$onTaskEnqueued(ChunkGenerationTask task, CallbackInfo ci) {
        if (SYNC_RELEASE
                && ((team.visceral.organellium.impl.mixin.features.server.ChunkGenerationTaskAccess) task)
                        .isMarkedForCancellation()) {
            // Fuera del sorter: la cancelada solo drena/libera, jamas hace trabajo.
            ci.cancel();
            CompletableFuture<?> f = task.runUntilWait();
            if (f != null) {
                f.thenRun(() -> this.runGenerationTask(task));
            }
            return;
        }
        ChunkDispatchStats.getInstance().onTaskEnqueued(task);
    }
}
