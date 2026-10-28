// [DELTA] (2026-10-28) ADR-0021 v2: claim de escritura por CAPA (radio del step).
//
// POR QUE: con N hilos drenando tareas distintas, el unico punto donde dos centros pueden
// escribir el MISMO chunk es FEATURES (`blockStateWriteRadius == 1`: escribe en los 8 vecinos).
// Dos FEATURES a Chebyshev <= 2 comparten region de escritura y `PalettedContainer` lo detecta
// con aborto mutuo (chunk envenenado, ver scheduler-design.md). La capa reclama sus (2r+1)^2
// celdas antes de ejecutarse y las suelta al terminar; con r=0 el claim es el propio chunk, que
// nunca colisiona con otro centro (chunks distintos) => no cuesta paralelismo.
//
// El resto de capas asincronas (BIOMES/NOISE/LUZ) escriben solo su chunk y su finalizacion la
// garantiza la barrera de la tarea, asi que el claim por capa basta. (o_o)
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.worldgen.pastor.PastorBomba;

@Mixin(ChunkGenerationTask.class)
public abstract class ChunkGenerationTaskCamadaMixin {

    /** Antes de ejecutar la capa `status`: reclamar su region de escritura (bloquea si choca). */
    @Inject(method = "scheduleLayer", at = @At("HEAD"))
    private void organellium$reclamarCapa(ChunkStatus status, boolean needsGeneration, CallbackInfo ci) {
        PastorBomba.entrarCapa((ChunkGenerationTask) (Object) this, status);
    }

    /** La capa ya se ejecuto (inline o encolada): soltar. (o_-) */
    @Inject(method = "scheduleLayer", at = @At("RETURN"))
    private void organellium$soltarCapa(ChunkStatus status, boolean needsGeneration, CallbackInfo ci) {
        PastorBomba.salirCapa();
    }
}