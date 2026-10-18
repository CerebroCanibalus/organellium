// [DELTA] Organellium (2026-10-18) - Module: worldgen/mixin/server
//
// HOOK DEL DRENAJE MID-TICK (gate `organellium.midtick.drain`, default FALSE).
//
// Punto de inyeccion = el MISMO que usa C2ME: el loop de chunks dentro de `ServerChunkCache.tickChunks`,
// antes de cada `ServerLevel.tickChunk(LevelChunk, int)`. El tick visita ~289 chunks, asi que este
// hook se llama ~289 veces por tick y el intervalo de 100 us decide cuando pollear de verdad.
//
// Por que ahi y no en ServerTickEvent: el evento corre UNA vez por tick (50 ms) => granularidad
// demasiado gruesa para un intervalo de 100 us. La gracia es usar los HUECOS dentro del tick (^o^)
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import team.visceral.organellium.worldgen.MidTickDrain;

@Mixin(ServerChunkCache.class)
public class MidTickDrainMixin {

    @Shadow @Final private ServerLevel level;

    @Inject(
            method = "tickChunks",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;tickChunk"
                            + "(Lnet/minecraft/world/level/chunk/LevelChunk;I)V")
    )
    private void organellium$drainMidTick(CallbackInfo ci) {
        MidTickDrain.drain(this.level);
    }
}
