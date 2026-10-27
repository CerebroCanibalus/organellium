// [DELTA] (2026-10-27) Observador del robo de cohorte (S3-d): cada ChunkGenerationTask se
// apunta en VISTOS (pos-long -> task) al entrar en SU runUntilWait - cualquier llamada, incluido
// el propio robo. Sin esto el robador no tiene como encontrar el task de un vecino (holder.task
// es privado y el campo vive en la superclase: la landmine del @Shadow-superclass de hoy dice
// NO tocarlo; el registro propio con publicos (getCenter/getPos) es el camino limpio).
//
// Incluye la SEGUNDA pieza del invariante: `releaseClaim` idempotente por task. Vanilla suelta
// el claim exactamente una vez por task (aparcada=vigilada => el wake que completa la cadena
// consume el unico mensaje). El robo puede COMPLETAR la cadena desde el mensaje de otro: el
// wake viejo del vecino (F0 ya completo) sigue en vuelo y su mensaje ejecutaria releaseClaim
// OTRA VEZ => doble decremento de refcounts de holders (liberacion prematura = corruption).
// Con esta puerta el segundo releaseClaim es no-op exacto. No cambia semantica vanilla: en
// vanilla el caso no existe; si existiera (bug), cancelarlo es lo correcto.
// Coste con flag OFF: una lectura de boolean estatica por llamada. Flag del par:
// `organellium.dispatch.cohorte` (default OFF). (⌒‿⌒)
package team.visceral.organellium.worldgen.mixin.server;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.OrganelliumDispatchCohorte;

@Mixin(ChunkGenerationTask.class)
public abstract class ChunkGenerationTaskCohortObserveMixin {

    @Unique
    private final AtomicBoolean organellium$claimSoltado = new AtomicBoolean();

    @Inject(method = "runUntilWait", at = @At("HEAD"))
    private void organellium$apuntarTarea(CallbackInfoReturnable<CompletableFuture<?>> cir) {
        if (!OrganelliumDispatchCohorte.ACTIVO) {
            return;
        }
        ChunkGenerationTask self = (ChunkGenerationTask) (Object) this;
        GenerationChunkHolder center = self.getCenter();
        ChunkPos p = center.getPos();
        OrganelliumDispatchCohorte.VISTOS.put(ChunkPos.asLong(p.x, p.z), self);
    }

    @Inject(method = "releaseClaim", at = @At("HEAD"), cancellable = true)
    private void organellium$soltarUnaVez(CallbackInfo ci) {
        if (!OrganelliumDispatchCohorte.ACTIVO) {
            return;
        }
        if (this.organellium$claimSoltado.getAndSet(true)) {
            ci.cancel();
        }
    }
}
