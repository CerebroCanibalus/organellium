// [DELTA] Organellium (2026-10-20) - Module: neoforge - REQUEST server-side (ancla correcta).
//
// QUE MIDE:
//   El instante en que el SERVIDOR se compromete a dejar un chunk en FULL. Esa es la
//   "demanda" que siente el jugador (el chunk que le van a mandar).
//
// POR QUE NO `ChunkMap.scheduleGenerationTask` (la primera version, que se descarto):
//   `scheduleGenerationTask` se llama una vez por CAPA: al generar un chunk, vanilla programa
//   el status SS de un cuadrado de radio 8 (289 chunks) => el "request" de un chunk se
//   multiplica por el numero de capas y por el numero de vecinos. Medido en la primera
//   corrida: `vuelo=241` con `L=27` predicho => **DESCUADRE** => el instrumento mezclaba
//   poblaciones (la regla del proyecto: si la suma no cierra, el instrumento miente).
//
//   El ancla correcta es `GenerationChunkHolder.scheduleChunkGenerationTask` con status FULL:
//   se llama UNA vez por chunk, para el chunk que el jugador esta pidiendo (los 8 vecinos del
//   radio 1 piden status menores, que no se filtran).
//
//   Con esto el conjunto de "request" y el de "ready" son el MISMO (los chunks que llegan a
//   FULL) => la Ley de Little cierra.
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.ServerChunkPipeline;

import java.util.concurrent.CompletableFuture;

@Mixin(GenerationChunkHolder.class)
public abstract class MixinGenerationChunkHolderPipeline {

    /** `GenerationChunkHolder.getPos()` (public en el target). */
    @Shadow
    public abstract ChunkPos getPos();

    @Inject(method = "scheduleChunkGenerationTask", at = @At("HEAD"))
    private void organellium$request(ChunkStatus status, ChunkMap chunkMap,
                                     CallbackInfoReturnable<CompletableFuture<ChunkResult<ChunkAccess>>> cir) {
        if (status != ChunkStatus.FULL) {
            return;
        }
        ServerChunkPipeline.getInstance().request(this.getPos(), status);
    }
}
