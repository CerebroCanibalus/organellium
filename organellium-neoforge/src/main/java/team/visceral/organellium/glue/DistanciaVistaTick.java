// [DELTA] LUMINA PERF (2026-12-21): aplica `organellium.render.distancia` (>32) en el cliente.
// Separado de OrganelliumCliente (que vive en el bus MOD) porque ClientTickEvent va en el bus GAME;
// la anotacion `Dist.CLIENT` evita que un servidor dedicado cargue clases de cliente. (o_-)
package team.visceral.organellium.glue;

import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import team.visceral.organellium.Organellium;
import team.visceral.organellium.render.DistanciaVista;
import team.visceral.organellium.render.merma.Merma;

@EventBusSubscriber(modid = Organellium.MODID, value = Dist.CLIENT,
        bus = EventBusSubscriber.Bus.GAME)
public final class DistanciaVistaTick {

    private DistanciaVistaTick() {
    }

    @SubscribeEvent
    public static void onTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            Merma.actualizarSolicitada(0, false);
            return;
        }
        // [DELTA] MERMA (2026-12-22): la vista pedida manda para decidir si MERMA dibuja el lejano
        // (tambien si el harness la forzo sin el flag del archivo). (o_-)
        // [DELTA] MERMA (2026-12-23) OPCIONES: en multijugador remoto manda el servidor; MERMA y
        // el horizonte >32 solo se aplican en mundo local (servidor integrado). (o_-)
        boolean local = mc.getSingleplayerServer() != null;
        Merma.actualizarSolicitada(local ? mc.options.renderDistance().get() : 0, local);
        if (local) {
            DistanciaVista.aplicarFlag(mc);
        }
    }
}
