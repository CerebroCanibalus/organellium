// [DELTA] (2026-10-31) - Module: neoforge
//
// LOS COMANDOS DE CLIENTE, EN SU PROPIA CLASE.
//
// POR QUE OTRA CLASE: el `@EventBusSubscriber` declara UN bus. Los comandos de cliente viven en el
// bus de JUEGO (`RegisterClientCommandsEvent`) y el resto del setup en el bus de MODS
// (`FMLClientSetupEvent`). Y NINGUNA de las dos clases puede ser alcanzable desde la clase del mod:
// el verificador cargaria la clase y con ella `net.minecraft.client.*`, que en el servidor no existe
// (MEDIDO 31-10: el servidor dedicado reventaba al construir el mod).
package team.visceral.organellium;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.common.EventBusSubscriber.Bus;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;

import team.visceral.organellium.glue.OrganelliumClientCommands;
import team.visceral.organellium.render.bridge.cauce.metrics.CauceClientCommands;
import team.visceral.organellium.render.profiling.RenderProfileClientCommands;

/** Los comandos de cliente. Ver la cabecera. (o_-) */
@EventBusSubscriber(value = Dist.CLIENT, bus = Bus.GAME, modid = Organellium.MODID)
public final class OrganelliumClienteComandos {

    private OrganelliumClienteComandos() {
    }

    /** [DELTA] (2026-10-31) Los comandos (el nuevo y los dos viejos). (o_-) */
    @SubscribeEvent
    public static void onRegisterCommands(final RegisterClientCommandsEvent event) {
        // New unified dispatcher (preferred)
        OrganelliumClientCommands.register(event.getDispatcher());

        // Legacy dispatchers - deprecated but kept for muscle-memory
        CauceClientCommands.register(event.getDispatcher());
        RenderProfileClientCommands.register(event.getDispatcher());
    }
}
