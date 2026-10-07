// [DELTA] Organellium (2026-10-06) - Module: neoforge - E2 (mecanismo B)
package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.ChunkMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.impl.server.ChunkDispatchStats;

/**
 * E2: estampa [A] en el enqueue de la tarea de generacion.
 *
 * <p>Via real (extract ChunkMap:655): {@code runGenerationTask} hace
 * {@code worldgenMailbox.tell(message(pos, ...))} — el ENTRY de este metodo es
 * el momento "tarea lista, a punto de entrar a la cola del sorter". Se registra
 * tanto el dispatch inicial ({@code runGenerationTasks}) como cada resume
 * ({@code future.thenRun(() -> runGenerationTask(task))}).</p>
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapDispatchMixin {

    @Inject(method = "runGenerationTask", at = @At("HEAD"))
    private void organellium$onTaskEnqueued(ChunkGenerationTask task, CallbackInfo ci) {
        ChunkDispatchStats.getInstance().onTaskEnqueued(task);
    }
}
