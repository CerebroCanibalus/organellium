// [DELTA] MERMA (2026-12-22) - Module: neoforge
//
// El servidor integrado copia `options.renderDistance` y `options.simulationDistance` a
// PlayerList cada tick. Con MERMA los dos se limitan al anillo cercano: sin esto el servidor
// generaria 63.001 columnas (vista 128) y volveria el muro de heap; la simulacion a 128 haria
// lo mismo por tickets. (o_-)
package team.visceral.organellium.render.mixin.merma;

import net.minecraft.client.OptionInstance;
import net.minecraft.client.server.IntegratedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import team.visceral.organellium.render.merma.Merma;

@Mixin(IntegratedServer.class)
public abstract class IntegratedServerMermaMixin {

    @Redirect(method = "tickServer",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/OptionInstance;get()Ljava/lang/Object;",
                    ordinal = 0))
    private Object merma$renderDistance(OptionInstance<Integer> inst) {
        return Merma.limitarServidor(inst.get()); // (o_-)
    }

    @Redirect(method = "tickServer",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/OptionInstance;get()Ljava/lang/Object;",
                    ordinal = 1))
    private Object merma$simulationDistance(OptionInstance<Integer> inst) {
        int v = inst.get();
        // [DELTA] MERMA (2026-12-23) HOTFIX: mismo criterio que el render distance: decide la
        // vista PEDIDA (`Merma.lejos`), no `activa()` (que aun es false en el primer tick). (o_-)
        net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
        int pedido = mc != null && mc.options != null ? mc.options.renderDistance().get() : v;
        if (!Merma.lejos(pedido)) {
            return v;
        }
        return Math.max(2, Math.min(v, Merma.cerca())); // (o_-)
    }
}
