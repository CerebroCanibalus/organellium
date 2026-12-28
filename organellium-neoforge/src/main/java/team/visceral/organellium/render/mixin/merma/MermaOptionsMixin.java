// [DELTA] MERMA (2026-12-22) - Module: neoforge
//
// El cliente pide vista 128 en `options.renderDistance` (para niebla/proyeccion), pero al
// servidor no le puede viajar un 128: `ClientInformation.viewDistance` es un byte con signo
// (128 -> -128 -> clamp a 2) y ademas con MERMA el servidor solo debe cargar el anillo cercano.
// Se sustituye el valor del paquete por `Merma.limitarServidor`. (o_-)
package team.visceral.organellium.render.mixin.merma;

import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.server.level.ClientInformation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.render.VistaServidor;
import team.visceral.organellium.render.merma.Merma;

@Mixin(Options.class)
public abstract class MermaOptionsMixin {

    @Inject(method = "buildPlayerInformation", at = @At("RETURN"), cancellable = true)
    private void merma$viewDistance(CallbackInfoReturnable<ClientInformation> cir) {
        ClientInformation info = cir.getReturnValue();
        if (info == null) {
            return;
        }
        int v = info.viewDistance();
        int out;
        Minecraft mc = Minecraft.getInstance();
        boolean local = mc != null && mc.getSingleplayerServer() != null;
        if (local) {
            // [DELTA] MERMA (2026-12-23) HOTFIX: mundo local, SIEMPRE por `limitarServidor` (que
            // decide con la vista pedida, no con `activa()`: al entrar aun no hay jugador y un
            // 124 llegaba tal cual al servidor integrado). <=32 sale intacto. (o_-)
            out = Merma.limitarServidor(v);
        } else {
            // Multijugador remoto (o MERMA apagado): la opcion del cliente NO manda; se manda el
            // valor pedido pero sin desbordar el byte con signo y el servidor decide que sirve. (o_-)
            out = Math.min(v, VistaServidor.MAX);
        }
        if (out != v) {
            cir.setReturnValue(new ClientInformation(info.language(), out,
                    info.chatVisibility(), info.chatColors(), info.modelCustomisation(),
                    info.mainHand(), info.textFilteringEnabled(), info.allowsListing())); // (o_-)
        }
    }
}
