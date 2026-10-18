// [DELTA] Organellium (2026-10-18) - Module: worldgen/mixin/server
//
// HOOK DEL DRENAJE MID-TICK (gate `organellium.midtick.drain`, default FALSE).
//
// PUNTO DE INYECCION: el HEAD de `ServerChunkCache.tickChunks`.
//
// HISTORIA (importante): la primera version enganchaba ANTES de
// `ServerLevel.tickChunk(LevelChunk, int)` dentro del loop de chunks -- el mismo punto que usa C2ME,
// que da granularidad por chunk. **Ese punto NO se alcanza en las corridas del harness**: medido,
// el hook disparaba ~300 veces en 1,5 s durante la CARGA del mundo y despues nunca mas, asi que el
// poll no corria, no habia reporte, y el A/B del drenaje midio un NO-OP (neutro, -2,1%).
// El HEAD de `tickChunks` garantiza UNA llamada por tick y es VERIFICABLE: si el reporte no sale,
// se sabe que el problema es otro, no el enganche.
//
// Granularidad: una llamada por tick, y el intervalo (100 us) deja pasar una sola por tick en la
// practica => drena ~1 tarea por tick. Es menos fino que C2ME (que pollea dentro del loop de
// chunks), pero es medible y honesto. Subir la granularidad exige encontrar un punto que SI se
// alcance por chunk en regimen (pendiente, con evidencia del reporte).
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

    @Inject(method = "tickChunks", at = @At("HEAD"))
    private void organellium$drainMidTick(CallbackInfo ci) {
        MidTickDrain.drain(this.level);
    }
}
