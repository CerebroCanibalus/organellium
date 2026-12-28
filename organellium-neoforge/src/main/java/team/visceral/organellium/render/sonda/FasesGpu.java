// [DELTA] DISECCION (2026-12-20) - Module: neoforge
//
// LAS MARCAS DE FASE DE LA GPU DEL FRAME ENTERO.
//
// POR QUE EXISTE. El `FrameTimer` solo tenia marcas dentro del tick del campo (indices 2..9) y el
// total del frame (0..1). Con eso "GPU = 1,9 ms" no decia si el coste era terreno (con el muestreo
// por vertice de LUMINA), entidades, cielo o GUI. Esta clase escribe una marca de timestamp al
// final de cada etapa de `RenderLevelStageEvent`, que es el punto de extension oficial y ya corre
// una vez por frame en el hilo de render.
//
// ORDEN REAL DEL FRAME (ver `FrameTimer.MARCAS`):
//   AFTER_SKY (inicio y fin los escribe `VulkanDynLightFeed`) -> terreno opaco (solid/cutoutMipped/
//   cutout) -> entidades -> block entities -> translucido -> particulas -> clima -> after nivel.
//
// LO QUE NO HACE: no corre en menu (sin nivel no hay etapas), no toca el renderer y con el
// FrameTimer ausente es un return. (o_-)
package team.visceral.organellium.render.sonda;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.vulkanmod.vulkan.FrameTimer;
import net.vulkanmod.vulkan.Renderer;
import org.lwjgl.vulkan.VkCommandBuffer;
import team.visceral.organellium.Organellium;

@EventBusSubscriber(modid = Organellium.MODID, value = Dist.CLIENT,
        bus = EventBusSubscriber.Bus.GAME)
public final class FasesGpu {

    private FasesGpu() {
    }

    /**
     * Una marca por etapa. PRIORIDAD LOWEST para que las marcas queden DESPUES de los handlers de
     * esa etapa (si no, el trabajo GPU encolado por un handler de la misma etapa caeria en la
     * siguiente). (o_-)
     */
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        FrameTimer ft = FrameTimer.instance();
        if (ft == null) {
            return;
        }
        int marca;
        RenderLevelStageEvent.Stage s = event.getStage();
        if (s == RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS) {
            marca = FrameTimer.M_OPACO_FIN;
        } else if (s == RenderLevelStageEvent.Stage.AFTER_ENTITIES) {
            marca = FrameTimer.M_ENTIDADES_FIN;
        } else if (s == RenderLevelStageEvent.Stage.AFTER_BLOCK_ENTITIES) {
            marca = FrameTimer.M_BE_FIN;
        } else if (s == RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            marca = FrameTimer.M_TRANSLUCIDO_FIN;
        } else if (s == RenderLevelStageEvent.Stage.AFTER_PARTICLES) {
            marca = FrameTimer.M_PARTICULAS_FIN;
        } else if (s == RenderLevelStageEvent.Stage.AFTER_WEATHER) {
            marca = FrameTimer.M_CLIMA_FIN;
        } else if (s == RenderLevelStageEvent.Stage.AFTER_LEVEL) {
            marca = FrameTimer.M_NIVEL_FIN;
        } else {
            return;
        }
        VkCommandBuffer cb = Renderer.getCommandBuffer();
        if (cb == null || !Renderer.isRecording()) {
            return;
        }
        ft.cmdMarca(cb, Renderer.getCurrentFrame(), marca);   // (^_^)
    }
}
