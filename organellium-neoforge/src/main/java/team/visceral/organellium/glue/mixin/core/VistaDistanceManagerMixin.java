// [DELTA] LUMINA PERF (2026-12-21): sube el radio del `PlayerTicketTracker` de vanilla.
//
// vanilla: en `DistanceManager.<init>` se crea `new PlayerTicketTracker(32)`. Ese 32 es el
// `maxDistance` del BFS `FixedPlayerDistanceChunkTracker` (guarda distancias en Long2ByteMap):
// los chunks a mas de 32 de un jugador NO entran en el mapa y `haveTicketFor` nunca les da el
// ticket PLAYER => no se cargan ni se envian aunque el cliente pida 48.
// Se cambia SOLO ese 32 (unico `int 32` del constructor) por `VistaServidor.radio()`, que con el
// flag a 0 vale 32 (identico a vanilla). Ver VistaServidor para el tope 125. (o_-)
package team.visceral.organellium.glue.mixin.core;

import net.minecraft.server.level.DistanceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import team.visceral.organellium.render.VistaServidor;

@Mixin(DistanceManager.class)
public abstract class VistaDistanceManagerMixin {

    @ModifyConstant(method = "<init>", constant = @Constant(intValue = 32))
    private int organellium$radioTicketsJugador(int original) {
        return VistaServidor.radio(); // (o_-)
    }
}
