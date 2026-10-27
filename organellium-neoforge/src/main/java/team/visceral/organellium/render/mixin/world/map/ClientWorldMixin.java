// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.mixin.world.map;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.apache.commons.lang3.Validate;
import team.visceral.organellium.render.bridge.cauce.metrics.ChunkLifecycleMetrics;
import team.visceral.organellium.render.chunk.map.ChunkStatus;
import team.visceral.organellium.render.chunk.map.ChunkTracker;
import team.visceral.organellium.render.chunk.map.ChunkTrackerHolder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;


@Mixin(ClientLevel.class)
public class ClientWorldMixin implements ChunkTrackerHolder {
    @Unique
    private final ChunkTracker chunkTracker = new ChunkTracker();

    @Override
    public ChunkTracker sodium$getTracker() {
        return Validate.notNull(this.chunkTracker);
    }

    @Inject(method = "onChunkLoaded", at = @At("RETURN"))
    private void markLoaded(ChunkPos pChunkPos, CallbackInfo ci) {
        this.chunkTracker.onChunkStatusAdded(pChunkPos.x, pChunkPos.z, ChunkStatus.FLAG_HAS_BLOCK_DATA);
        // [DELTA] 2026-10-20 - MARCA "READY" AGNOSTICA DEL BACKEND.
        //
        // POR QUE: la marca "ready" que usa la telemetica de Cauce vivia en
        // `OrganelliumWorldRenderer` (camino GL). Con el backend canonico **VULKAN** el
        // MixinPlugin apaga TODOS los mixins del camino GL (`GL_PATH_PREFIXES` = "render/", ...)
        // => ese renderer nunca corre => `ChunkLifecycleMetrics.tick()` nunca se llama => **la
        // linea [Cauce] no aparecia en NINGUN log del build canonico** => el instrumento del
        // pipeline del cliente estaba MUERTO y las cifras que el proyecto citaba (received->ready
        // p50 242ms / p95 3,6s) venian de corridas con el backend GL.
        //
        // El fix: marcar "ready" en el momento AGNOSTICO en que el chunk entra en el nivel
        // (`ClientLevel.onChunkLoaded`), que existe en los dos backends. La latencia que queda
        // es "paquete recibido -> chunk en el nivel" (que es lo que el jugador siente: el chunk
        // llego), no "-> listo para mallar" (que es del camino GL).
        ChunkLifecycleMetrics.getInstance().recordChunkStatusReady((ClientLevel) (Object) this, pChunkPos.x, pChunkPos.z);
    }

    @Inject(method = "unload", at = @At("RETURN"))
    private void markUnloaded(LevelChunk chunk, CallbackInfo ci) {
        this.chunkTracker.onChunkStatusRemoved(chunk.getPos().x, chunk.getPos().z, ChunkStatus.FLAG_HAS_BLOCK_DATA);
    }
}
