// [DELTA] MERMA (2026-12-24) - Module: neoforge
//
// LUPA DE MERMA CON EL CATALEJO. El zoom de vanilla (spyglass, primera persona) baja el FOV a
// 0.1x: el paso geometrico que era aceptable a 800 bloques se queda grueso mirando con el
// catalejo. Este oyente lee el FOV EFECTIVO del frame (ViewportEvent.ComputeFov, que ya llega
// con el modificador de `AbstractClientPlayer.getFieldOfViewModifier`) y publica el factor de
// zoom con histeresis (la politica pura vive en `Merma`: factorCrudo/factorZoom/pasoParaZoom).
// OJO: `GameRenderer.renderItemInHand` dispara otro ComputeFov con usedConfiguredFov=false y
// 70 fijo DESPUES del renderLevel; ese se ignora o pisaria el valor bueno. (o_-)
package team.visceral.organellium.render.merma;

import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.common.EventBusSubscriber.Bus;
import net.neoforged.neoforge.client.event.ViewportEvent;
import team.visceral.organellium.Organellium;
import team.visceral.organellium.glue.config.OrganelliumFlags;

@EventBusSubscriber(value = Dist.CLIENT, bus = Bus.GAME, modid = Organellium.MODID)
public final class MermaZoom {

    /** Interruptor de la lupa (control ON/OFF para humos y A/B). (o_-) */
    private static final boolean HABILITADO =
            OrganelliumFlags.getBoolean("organellium.merma.zoom", true);

    private static volatile double fov = 0.0;
    private static volatile boolean hayFov = false;
    private static volatile boolean enZoom = false;

    private MermaZoom() {
    }

    /** FOV efectivo del frame (con el zoom del catalejo ya aplicado). (o_-) */
    @SubscribeEvent
    public static void alCalcularFov(ViewportEvent.ComputeFov evento) {
        if (!evento.usedConfiguredFov()) {
            return; // el de la mano (70 fijo) no es el del mundo. (o_-)
        }
        fov = evento.getFOV();
        hayFov = true;
    }

    /**
     * Factor de zoom vigente: `Merma.ZOOM_FACTOR` con el catalejo, 1.0 si no. Actualiza el latch
     * de histeresis; se llama una vez por frame desde el tick de MERMA (hilo de render). (o_-)
     */
    public static double factor() {
        if (!HABILITADO) {
            enZoom = false;
            return 1.0; // (o_-)
        }
        double f = fov;
        if (!hayFov || f <= 0.01) {
            return enZoom ? Merma.ZOOM_FACTOR : 1.0; // (o_-)
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.options == null) {
            return 1.0; // (o_-)
        }
        double base = mc.options.fov().get();
        double crudo = Merma.factorCrudo(base, f);
        double z = Merma.factorZoom(enZoom, crudo);
        enZoom = z > 1.0;
        return z; // (o_-)
    }
}
