// [DELTA] PUNTUAL (2026-12-19) - Module: neoforge
//
// EL TRACKER, AL FINAL DEL TICK DEL NIVEL: despues de que las entidades se muevan (y de
// `entityManager.tick()`), que es el orden que tenia antes de 1.14. La invocacion usa el mismo
// metodo `ServerLevel.getChunkSource().chunkMap` y el invoker de `ChunkMapPulsoAccessor`. (o_-)
package team.visceral.organellium.glue.mixin.pulso;

import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.glue.pulso.Pulso;

import java.util.function.BooleanSupplier;

@Mixin(ServerLevel.class)
public abstract class ServerLevelPulsoMixin {

    @Inject(method = "tick(Ljava/util/function/BooleanSupplier;)V", at = @At("TAIL"))
    private void pulso$tickearAlFinal(BooleanSupplier haveTime, CallbackInfo ci) {
        if (!Pulso.activo()) {
            return;
        }
        ServerLevel nivel = (ServerLevel) (Object) this;
        ((ChunkMapPulsoAccessor) nivel.getChunkSource().chunkMap).pulso$tick();
        Pulso.tickMovido();
    }
}
