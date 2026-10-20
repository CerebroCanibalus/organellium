// [DELTA] Organellium (2026-10-20) - Module: neoforge - FIN de la latencia server-side.
//
// QUE HACE:
//   Marca el instante en que el chunk queda FULL y listo para enviarse. La otra punta de la
//   sonda es `ChunkMap.scheduleGenerationTask` (el servidor se compromete a generarlo), que se
//   marca en `ChunkMapSchedulingMixin`.
//
// POR QUE `prepareTickingChunk` y no `onChunkReadyToSend`:
//   `onChunkReadyToSend` es PRIVADO y se llama DENTRO de la cadena de `prepareTickingChunk`
//   (ChunkMap.java:670-691), con un salto extra por el executor del main thread. El future
//   publico de `prepareTickingChunk` cierra exactamente en "FULL + post-procesado", que es la
//   latencia que el jugador siente. Ademas es metodo PUBLICO: no depende de un nombre
//   privado que un patch de NeoForge pueda renombrar (si eso pasara, el mixin no aplicaria y
//   el error seria silencioso).
//
// LIMITE DECLARADO: solo cuentan los chunks que llegan a TICKING (los que no tickean no
// generan request/ready). Es el mismo conjunto que el jugador ve.
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkResult;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.ServerChunkPipeline;

import java.util.concurrent.CompletableFuture;

@Mixin(ChunkMap.class)
public abstract class MixinChunkMapPipelineProbe {

    @Inject(method = "prepareTickingChunk", at = @At("RETURN"))
    private void organellium$onReady(ChunkHolder holder,
                                     CallbackInfoReturnable<CompletableFuture<ChunkResult<LevelChunk>>> cir) {
        CompletableFuture<ChunkResult<LevelChunk>> future = cir.getReturnValue();
        if (future == null || holder == null) {
            return;
        }
        ChunkPos pos = holder.getPos();
        // whenComplete: corre en el hilo que completa (el main thread). Trabajo minimo.
        future.whenComplete((result, error) ->
                ServerChunkPipeline.getInstance().ready(pos, error == null && result != null && result.isSuccess()));
    }
}
