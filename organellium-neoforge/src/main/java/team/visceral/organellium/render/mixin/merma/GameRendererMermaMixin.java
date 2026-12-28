// [DELTA] MERMA (2026-12-22) - Module: neoforge
//
// Con MERMA la vista efectiva de vanilla es la del anillo cercano (16 chunks) porque el servidor
// solo manda esos chunks. La niebla y el plano lejano de la camara, en cambio, tienen que llegar
// a la vista PEDIDA (128 chunks): se redirige `getEffectiveRenderDistance()` en `renderLevel`.
// (El fondo del plano ya es infinito por el mixin del vendor, no se toca). (o_-)
package team.visceral.organellium.render.mixin.merma;

import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import team.visceral.organellium.render.merma.Merma;

@Mixin(GameRenderer.class)
public abstract class GameRendererMermaMixin {

    @Redirect(method = "renderLevel(Lnet/minecraft/client/DeltaTracker;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/Options;getEffectiveRenderDistance()I"))
    private int merma$vistaLejana(Options options) {
        int efectiva = options.getEffectiveRenderDistance();
        Minecraft mc = Minecraft.getInstance();
        // [DELTA] MERMA (2026-12-23) OPCIONES: en multijugador remoto manda el servidor; niebla y
        // plano lejano se quedan como vanilla. (o_-)
        if (!Merma.activa() || mc == null || mc.getSingleplayerServer() == null) {
            return efectiva;
        }
        return Merma.distanciaCliente(efectiva, options.renderDistance().get()); // (o_-)
    }
}
