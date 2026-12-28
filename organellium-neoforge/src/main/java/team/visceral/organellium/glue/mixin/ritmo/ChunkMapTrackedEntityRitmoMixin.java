// [DELTA] RITMO (2026-12-19) - Module: neoforge
//
// FRESCURA DE POSICIONES EN SINGLEPLAYER: `ChunkMap$TrackedEntity` construye el `ServerEntity`
// con `updateInterval` (cada cuantos ticks manda cambios). En singleplayer real lo bajamos a 1
// (todos los ticks) para que el cliente no interpole contra posiciones viejas; en multijugador y
// servidor dedicado se queda el intervalo del tipo de entidad (vanilla exacto). (o_-)
package team.visceral.organellium.glue.mixin.ritmo;

import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import team.visceral.organellium.glue.ritmo.Ritmo;

@Mixin(targets = "net.minecraft.server.level.ChunkMap$TrackedEntity")
public abstract class ChunkMapTrackedEntityRitmoMixin {

    @ModifyArg(method = "<init>",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerEntity;<init>(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Entity;IZLjava/util/function/Consumer;)V"),
            index = 2)
    private int ritmo$intervaloSingleplayer(int intervalo, @Local(argsOnly = true) Entity entidad) {
        if (!Ritmo.animacionActiva() || entidad == null) {
            return intervalo;
        }
        if (entidad.level() instanceof ServerLevel nivel) {
            MinecraftServer srv = nivel.getServer();
            if (srv != null && srv.isSingleplayer() && !srv.isPublished()) {
                return 1;
            }
        }
        return intervalo;
    }
}
