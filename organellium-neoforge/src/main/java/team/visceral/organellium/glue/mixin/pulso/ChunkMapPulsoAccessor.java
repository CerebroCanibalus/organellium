// [DELTA] PUNTUAL (2026-12-19) - Module: neoforge
//
// ACCESOR DEL TRACKER: `ChunkMap.tick()` es protected y el mixin de `ServerLevel` vive en otro
// paquete; el invoker lo llama sin abrir visibilidad. (o_-)
package team.visceral.organellium.glue.mixin.pulso;

import net.minecraft.server.level.ChunkMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(ChunkMap.class)
public interface ChunkMapPulsoAccessor {

    @Invoker("tick")
    void pulso$tick();
}
