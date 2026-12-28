// [DELTA] RITMO (2026-12-19) - Module: neoforge
//
// AVISO DIRECTO DE FIN DE TICK DEL SERVIDOR INTEGRADO: al volver de `tickServer` el cliente ya
// puede tickear (no hace falta el paquete de red que usa la referencia: los dos hilos viven en
// esta JVM). Solo con cadencia activa y cliente al mando. (o_-)
package team.visceral.organellium.render.mixin.ritmo;

import net.minecraft.client.server.IntegratedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.glue.ritmo.Ritmo;

import java.util.function.BooleanSupplier;

@Mixin(IntegratedServer.class)
public abstract class IntegratedServerRitmoMixin {

    @Inject(method = "tickServer", at = @At("RETURN"))
    private void ritmo$servidorTermino(BooleanSupplier hasTimeLeft, CallbackInfo ci) {
        if (Ritmo.cadenciaActiva() && Ritmo.clienteManda()) {
            Ritmo.servidorTerminoTick();
        }
    }
}
