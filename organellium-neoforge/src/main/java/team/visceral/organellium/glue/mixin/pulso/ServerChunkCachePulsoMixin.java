// [DELTA] PUNTUAL (2026-12-19) - Module: neoforge
//
// EL TRACKER YA NO TICKEA EN `ServerChunkCache`: se cancela su llamada de siempre y se invoca al
// FINAL de `ServerLevel.tick()` (despues de entidades y block entities) => el cliente recibe las
// posiciones del tick que acaba de correr y la interaccion deja de llegar 1-3 ticks tarde
// (MC-297196). Con `organellium.pulso=false` los mixins ni se aplican (vanilla exacto). (o_-)
package team.visceral.organellium.glue.mixin.pulso;

import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import team.visceral.organellium.glue.pulso.Pulso;

@Mixin(ServerChunkCache.class)
public abstract class ServerChunkCachePulsoMixin {

    @Redirect(method = "tick(Ljava/util/function/BooleanSupplier;Z)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ChunkMap;tick()V"))
    private void pulso$noTickearAqui(ChunkMap chunkMap) {
        if (!Pulso.activo()) {
            ((ChunkMapPulsoAccessor) chunkMap).pulso$tick();
        }
    }
}
