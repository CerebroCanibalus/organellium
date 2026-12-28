// [DELTA] MERMA (2026-12-22) - Module: neoforge
//
// Defensa en el lado servidor: aunque un llamante pase vista 128 a `PlayerList.setViewDistance`,
// con MERMA activo el valor que se publica (y viaja en ClientboundLoginPacket) es el del anillo
// cercano. (o_-)
package team.visceral.organellium.glue.mixin.core;

import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import team.visceral.organellium.render.merma.Merma;

@Mixin(PlayerList.class)
public abstract class VistaPlayerListMixin {

    @ModifyVariable(method = "setViewDistance", at = @At("HEAD"), argsOnly = true)
    private int merma$limitarVista(int vista) {
        return Merma.limitarServidor(vista); // (o_-)
    }
}
