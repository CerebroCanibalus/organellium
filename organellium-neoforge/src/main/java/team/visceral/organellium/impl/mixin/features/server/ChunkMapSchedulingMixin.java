package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.impl.server.OrganelliumEngineBridge;

/**
 * Feeds the Organellium Engine scheduler with real chunks (F8, bridge fase 1).
 *
 * <p>Hooks {@link ChunkMap#scheduleGenerationTask} — called when vanilla schedules
 * a chunk for generation. The bridge registers the chunk in its DAG (12 phases)
 * and tracks scheduling for telemetry. Deliberately a no-op when the engine bridge
 * is disabled; does NOT replace or alter vanilla execution (observa + mide, patrón
 * F7).</p>
 */
// [DELTA] — F8: puente NeoForge — observación del scheduling de chunks.
@Mixin(ChunkMap.class)
public abstract class ChunkMapSchedulingMixin {

    @Inject(method = "scheduleGenerationTask",
            at = @At("HEAD"), cancellable = false)
    private void organellium$onChunkScheduled(ChunkStatus status, ChunkPos pos,
                                              CallbackInfoReturnable<ChunkGenerationTask> cir) {
        OrganelliumEngineBridge bridge = OrganelliumEngineBridge.getInstance();
        if (!bridge.isEnabled()) {
            return;
        }
        bridge.onChunkScheduled(pos.x, pos.z);
    }
}
